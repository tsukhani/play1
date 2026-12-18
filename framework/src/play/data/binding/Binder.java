package play.data.binding;

import org.apache.commons.lang3.StringUtils;
import play.Logger;
import play.Play;
import play.data.Upload;
import play.data.binding.types.*;
import play.data.validation.Validation;
import play.db.Model;
import play.exceptions.UnexpectedException;

import java.io.File;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The binder try to convert String values to Java objects.
 */
public abstract class Binder {
    public static final Object MISSING = new Object();
    private static final Object DIRECTBINDING_NO_RESULT = new Object();
    public static final Object NO_BINDING = new Object();

    // ConcurrentHashMap: register()/unregister() can fire from plugin lifecycle while requests
    // are reading this map; under virtual threads the contention surface is amplified.
    static final Map<Class<?>, TypeBinder<?>> supportedTypes = new ConcurrentHashMap<>();

    // Audit B2: cap the maximum sparse list index so a single request like
    // `items[10000000]=x` cannot allocate millions of null padding slots. Tunable
    // via `play.data.binding.maxCollectionIndex`. Indices beyond this limit are
    // silently dropped; the bound value at that index is ignored.
    private static int maxCollectionIndex() {
        if (Play.configuration == null) return 1024;
        try {
            return Integer.parseInt(Play.configuration.getProperty("play.data.binding.maxCollectionIndex", "1024"));
        } catch (NumberFormatException e) {
            return 1024;
        }
    }

    // Audit B3: cap the length of any string fed to BigDecimal/BigInteger so a
    // ~100k-digit number or `1e2147483647` cannot pin a CPU core during parsing.
    // Default of 64 chars accommodates standard scientific notation while rejecting
    // pathological inputs. Tunable via `play.data.binding.maxNumericLength`.
    private static int maxNumericLength() {
        if (Play.configuration == null) return 64;
        try {
            return Integer.parseInt(Play.configuration.getProperty("play.data.binding.maxNumericLength", "64"));
        } catch (NumberFormatException e) {
            return 64;
        }
    }

    // TODO: something a bit more dynamic? The As annotation allows you to inject your own binder
    static {
        supportedTypes.put(Date.class, new DateBinder());
        supportedTypes.put(File.class, new FileBinder());
        supportedTypes.put(File[].class, new FileArrayBinder());
        supportedTypes.put(LocalDateTime.class, new LocalDateTimeBinder());
        supportedTypes.put(LocalDate.class, new LocalDateBinder());
        supportedTypes.put(LocalTime.class, new LocalTimeBinder());
        supportedTypes.put(Instant.class, new InstantBinder());
        supportedTypes.put(ZonedDateTime.class, new ZonedDateTimeBinder());
        supportedTypes.put(OffsetDateTime.class, new OffsetDateTimeBinder());
        supportedTypes.put(OffsetTime.class, new OffsetTimeBinder());
        supportedTypes.put(Year.class, new YearBinder());
        supportedTypes.put(YearMonth.class, new YearMonthBinder());
        supportedTypes.put(Duration.class, new DurationBinder());
        supportedTypes.put(Model.BinaryField.class, new BinaryBinder());
        supportedTypes.put(Upload.class, new UploadBinder());
        supportedTypes.put(Upload[].class, new UploadArrayBinder());
        supportedTypes.put(Calendar.class, new CalendarBinder());
        supportedTypes.put(Locale.class, new LocaleBinder());
        supportedTypes.put(byte[].class, new ByteArrayBinder());
        supportedTypes.put(byte[][].class, new ByteArrayArrayBinder());
    }

    /**
     * Add custom binder for any given class
     * 
     * E.g. @{code Binder.register(BigDecimal.class, new MyBigDecimalBinder());}
     * 
     * NB! Do not forget to UNREGISTER your custom binder when applications is reloaded (most probably in method
     * onApplicationStop()). Otherwise you will have a memory leak.
     * 
     * @param clazz
     *            The class to register
     * @param typeBinder
     *            The custom binder
     * @param <T>
     *            The Class type to register
     * @see #unregister(java.lang.Class)
     */
    public static <T> void register(Class<T> clazz, TypeBinder<T> typeBinder) {
        supportedTypes.put(clazz, typeBinder);
    }

    /**
     * Remove custom binder that was add with method #register(java.lang.Class, play.data.binding.TypeBinder)
     * 
     * @param clazz
     *            The class to remove the custom binder
     * @param <T>
     *            The Class type to register
     */
    public static <T> void unregister(Class<T> clazz) {
        supportedTypes.remove(clazz);
    }

    // ConcurrentHashMap so request-path callers (especially virtual-thread workers) can
    // computeIfAbsent without HashMap structural-modification races and without duplicating
    // BeanWrapper construction under contention.
    static final Map<Class<?>, BeanWrapper> beanwrappers = new ConcurrentHashMap<>();

    static BeanWrapper getBeanWrapper(Class<?> clazz) {
        return beanwrappers.computeIfAbsent(clazz, BeanWrapper::new);
    }

    // PF-103: cache the Scala default-arg helper probe result so we don't throw
    // NoSuchMethodException per parameter bind in Java-only apps. The probe at the
    // MISSING branch below looks for `methodName$default$N` on the declaring class;
    // in pure-Java apps that lookup always misses, and the JDK-level stack-walk
    // cost is non-trivial under load. Key encodes the target slot (declaring class
    // + method name + parameter index); value is either the resolved Method or
    // NO_SCALA_DEFAULT — a static sentinel so a cache hit is one map lookup with
    // no allocation. Footprint is bounded by the app's action-method set.
    static final Map<String, Method> scalaDefaultMethodCache = new ConcurrentHashMap<>();
    private static final Method NO_SCALA_DEFAULT = noScalaDefaultSentinel();

    private static Method noScalaDefaultSentinel() {
        try {
            return Binder.class.getDeclaredMethod("scalaDefaultSentinel");
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unused")
    private static void scalaDefaultSentinel() {
        // Reflective sentinel target for scalaDefaultMethodCache (PF-103). Never invoked.
    }

    private static Method resolveScalaDefaultMethod(Method method, int parameterIndex) {
        String key = method.getDeclaringClass().getName()
                + "#" + method.getName()
                + "$default$" + parameterIndex;
        return scalaDefaultMethodCache.computeIfAbsent(key, k -> {
            try {
                return method.getDeclaringClass()
                        .getDeclaredMethod(method.getName() + "$default$" + parameterIndex);
            } catch (NoSuchMethodException e) {
                return NO_SCALA_DEFAULT;
            }
        });
    }

    public record MethodAndParamInfo(Object objectInstance, Method method, int parameterIndex) {}

    /**
     * Deprecated. Use bindBean() instead.
     * 
     * @param o
     *            Object to bind
     * @param name
     *            Name of the object
     * @param params
     *            List of the parameters
     * @return : The binding object
     */
    @Deprecated
    public static Object bind(Object o, String name, Map<String, String[]> params) {
        RootParamNode parentParamNode = RootParamNode.convert(params);
        Binder.bindBean(parentParamNode, name, o);
        return o;
    }

    @Deprecated
    public static Object bind(String name, Class<?> clazz, Type type, Annotation[] annotations, Map<String, String[]> params) {
        RootParamNode parentParamNode = RootParamNode.convert(params);
        return bind(parentParamNode, name, clazz, type, annotations);
    }

    public static Object bind(RootParamNode parentParamNode, String name, Class<?> clazz, Type type, Annotation[] annotations) {
        return bind(parentParamNode, name, clazz, type, annotations, null);
    }

    public static Object bind(RootParamNode parentParamNode, String name, Class<?> clazz, Type type, Annotation[] annotations,
            MethodAndParamInfo methodAndParamInfo) {
        ParamNode paramNode = parentParamNode.getChild(name, true);

        Object result = null;
        if (paramNode == null) {
            result = MISSING;
        }

        BindingAnnotations bindingAnnotations = new BindingAnnotations(annotations);

        if (bindingAnnotations.checkNoBinding()) {
            return NO_BINDING;
        }

        if (paramNode != null) {

            // Let a chance to plugins to bind this object
            result = Play.pluginCollection.bind(parentParamNode, name, clazz, type, annotations);
            if (result != null) {
                return result;
            }

            result = internalBind(paramNode, clazz, type, bindingAnnotations);
        }

        if (result == MISSING) {
            // Try the scala default. PF-103: cached probe; see scalaDefaultMethodCache above.
            if (methodAndParamInfo != null) {
                Method method = methodAndParamInfo.method();
                Method defaultMethod = resolveScalaDefaultMethod(method, methodAndParamInfo.parameterIndex());
                if (defaultMethod != NO_SCALA_DEFAULT) {
                    try {
                        return defaultMethod.invoke(methodAndParamInfo.objectInstance());
                    } catch (Exception e) {
                        logBindingNormalFailure(paramNode, e);
                        throw new UnexpectedException(e);
                    }
                }
            }

            // Return the correctly-typed primitive default rather than relying on int->Object
            // boxing (which would force a Long/Double/etc. unboxing cast at the call site).
            if (clazz.equals(boolean.class)) return false;
            if (clazz.equals(int.class))    return 0;
            if (clazz.equals(long.class))   return 0L;
            if (clazz.equals(double.class)) return 0d;
            if (clazz.equals(float.class))  return 0f;
            if (clazz.equals(short.class))  return (short) 0;
            if (clazz.equals(byte.class))   return (byte) 0;
            if (clazz.equals(char.class))   return ' ';
            return null;
        }

        return result;

    }

    protected static Object internalBind(ParamNode paramNode, Class<?> clazz, Type type, BindingAnnotations bindingAnnotations) {

        if (paramNode == null) {
            return MISSING;
        }

        if (paramNode.getValues() == null && paramNode.getAllChildren().size() == 0) {
            return MISSING;
        }

        if (bindingAnnotations.checkNoBinding()) {
            return NO_BINDING;
        }

        try {

            if (Enum.class.isAssignableFrom(clazz)) {
                return bindEnum(clazz, paramNode);
            }

            if (Map.class.isAssignableFrom(clazz)) {
                return bindMap(type, paramNode, bindingAnnotations);
            }

            if (Collection.class.isAssignableFrom(clazz)) {
                return bindCollection(clazz, type, paramNode, bindingAnnotations);
            }

            Object directBindResult = internalDirectBind(paramNode.getOriginalKey(), bindingAnnotations.annotations,
                    paramNode.getFirstValue(clazz), clazz, type);

            if (directBindResult != DIRECTBINDING_NO_RESULT) {
                // we found a value/result when direct binding
                return directBindResult;
            }

            // Must do the default array-check after direct binding, since some custom-binders checks for specific
            // arrays
            if (clazz.isArray()) {
                return bindArray(clazz, paramNode, bindingAnnotations);
            }

            if (!paramNode.getAllChildren().isEmpty()) {
                return internalBindBean(clazz, paramNode, bindingAnnotations);
            }

            return null; // give up
        } catch (NumberFormatException | ParseException | DateTimeParseException e) {
            logBindingNormalFailure(paramNode, e);
            addValidationError(paramNode);
        } catch (Exception e) {
            // TODO This is bad catch. I would like to remove it in next version.
            logBindingUnexpectedFailure(paramNode, e);
            addValidationError(paramNode);
        }
        return MISSING;
    }

    private static void addValidationError(ParamNode paramNode) {
        Validation.addError(paramNode.getOriginalKey(), "validation.invalid");
    }

    private static void logBindingUnexpectedFailure(ParamNode paramNode, Exception e) {
        Logger.error(e, "Failed to bind %s=%s", paramNode.getOriginalKey(), Arrays.toString(paramNode.getValues()));
    }

    private static void logBindingNormalFailure(ParamNode paramNode, Exception e) {
        Logger.debug("Failed to bind %s=%s: %s", paramNode.getOriginalKey(), Arrays.toString(paramNode.getValues()), e);
    }

    private static Object bindArray(Class<?> clazz, ParamNode paramNode, BindingAnnotations bindingAnnotations) {

        Class<?> componentType = clazz.getComponentType();

        int invalidItemsCount = 0;
        int size;
        Object array;
        String[] values = paramNode.getValues();
        if (values != null) {

            if (bindingAnnotations.annotations != null) {
                for (Annotation annotation : bindingAnnotations.annotations) {
                    if (annotation.annotationType().equals(As.class)) {
                        As as = ((As) annotation);
                        String separator = as.value()[0];
                        values = values[0].split(separator);
                    }
                }
            }

            size = values.length;
            array = Array.newInstance(componentType, size);
            for (int i = 0; i < size; i++) {
                String thisValue = values[i];
                try {
                    Array.set(array, i - invalidItemsCount, directBind(paramNode.getOriginalKey(), bindingAnnotations.annotations,
                            thisValue, componentType, componentType));
                } catch (Exception e) {
                    Logger.debug("Bad item #%s: %s", i, e);
                    invalidItemsCount++;
                }
            }
        } else {
            size = paramNode.getAllChildren().size();
            array = Array.newInstance(componentType, size);
            int i = 0;
            for (ParamNode child : paramNode.getAllChildren()) {
                Object childValue = internalBind(child, componentType, componentType, bindingAnnotations);
                if (childValue != NO_BINDING && childValue != MISSING) {
                    try {
                        Array.set(array, i - invalidItemsCount, childValue);
                    } catch (Exception e) {
                        Logger.debug("Bad item #%s: %s", i, e);
                        invalidItemsCount++;
                    }
                }
                i++;
            }
        }

        if (invalidItemsCount > 0) {
            // must remove some elements from the end..
            int newSize = size - invalidItemsCount;
            Object newArray = Array.newInstance(componentType, newSize);
            for (int i = 0; i < newSize; i++) {
                Array.set(newArray, i, Array.get(array, i));
            }
            array = newArray;
        }

        return array;
    }

    private static Object internalBindBean(Class<?> clazz, ParamNode paramNode, BindingAnnotations bindingAnnotations) {
        Object bean = createNewInstance(clazz);
        internalBindBean(paramNode, bean, bindingAnnotations);
        return bean;
    }

    private static <T> T createNewInstance(Class<T> clazz) {
        try {
            Constructor<T> constructor = clazz.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (InstantiationException | IllegalAccessException e) {
            Logger.warn("Failed to create instance of %s: %s", clazz.getName(), e);
            throw new UnexpectedException(e);
        } catch (NoSuchMethodException | InvocationTargetException e) {
            Logger.error("Failed to create instance of %s: %s", clazz.getName(), e);
            throw new UnexpectedException(e);
        }
    }

    /**
     * Invokes the plugins before using the internal bindBean.
     * 
     * @param rootParamNode
     *            List of parameters
     * @param name
     *            The object name
     * @param bean
     *            the bean object
     */
    public static void bindBean(RootParamNode rootParamNode, String name, Object bean) {

        // Let a chance to plugins to bind this object
        Object result = Play.pluginCollection.bindBean(rootParamNode, name, bean);
        if (result != null) {
            return;
        }

        ParamNode paramNode = StringUtils.isEmpty(name) ? rootParamNode : rootParamNode.getChild(name);

        try {
            internalBindBean(paramNode, bean, new BindingAnnotations());
        } catch (NumberFormatException e) {
            logBindingNormalFailure(paramNode, e);
            addValidationError(paramNode);
        }

    }

    /**
     * Does NOT invoke plugins
     * 
     * @param paramNode
     *            List of parameters
     * @param bean
     *            the bean object
     * @param annotations
     *            annotations associated with the object
     */
    public static void bindBean(ParamNode paramNode, Object bean, Annotation[] annotations) {
        internalBindBean(paramNode, bean, new BindingAnnotations(annotations));
    }

    private static void internalBindBean(ParamNode paramNode, Object bean, BindingAnnotations bindingAnnotations) {

        BeanWrapper bw = getBeanWrapper(bean.getClass());
        for (BeanWrapper.Property prop : bw.getWrappers()) {
            ParamNode propParamNode = paramNode.getChild(prop.getName());
            if (propParamNode != null) {
                // PF-271: with play.data.binding.requireBindable true, only a @Bindable property is set
                if (!BindableFields.allows(bean.getClass(), prop, propParamNode)) {
                    continue;
                }
                // Create new ParamsContext for this property
                Annotation[] annotations = null;
                // first we try with annotations resolved from property
                annotations = prop.getAnnotations();
                BindingAnnotations propBindingAnnotations = new BindingAnnotations(annotations, bindingAnnotations.getProfiles());
                Object value = internalBind(propParamNode, prop.getType(), prop.getGenericType(), propBindingAnnotations);
                if (value != MISSING) {
                    if (value != NO_BINDING) {
                        prop.setValue(bean, value);
                    }
                } else {
                    // retry without annotations resolved from property, but use input-annotations instead..
                    // This is actually necessary to parse Fixture (iso) dates
                    value = internalBind(propParamNode, prop.getType(), prop.getGenericType(), bindingAnnotations);
                    if (value != NO_BINDING && value != MISSING) {
                        prop.setValue(bean, value);
                    }
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Object bindEnum(Class<?> clazz, ParamNode paramNode) {
        if (paramNode.getValues() == null) {
            return MISSING;
        }

        String value = paramNode.getFirstValue(null);

        if (StringUtils.isEmpty(value)) {
            return null;
        }
        return Enum.valueOf((Class<? extends Enum>) clazz, value);
    }

    private static Object bindMap(Type type, ParamNode paramNode, BindingAnnotations bindingAnnotations) {
        Class<?> keyClass = String.class;
        Class<?> valueClass = String.class;
        if (type instanceof ParameterizedType) {
            keyClass = (Class<?>) ((ParameterizedType) type).getActualTypeArguments()[0];
            valueClass = (Class<?>) ((ParameterizedType) type).getActualTypeArguments()[1];
        }

        Map<Object, Object> r = new HashMap<>();

        for (ParamNode child : paramNode.getAllChildren()) {
            try {
                Object keyObject = directBind(paramNode.getOriginalKey(), bindingAnnotations.annotations, child.getName(), keyClass,
                        keyClass);
                Object valueObject = internalBind(child, valueClass, valueClass, bindingAnnotations);
                if (valueObject == NO_BINDING || valueObject == MISSING) {
                    valueObject = null;
                }
                r.put(keyObject, valueObject);
            } catch (ParseException | NumberFormatException | DateTimeParseException e) {
                // Just ignore the exception and continue on the next item
                logBindingNormalFailure(paramNode, e);
            } catch (Exception e) {
                // TODO This is bad catch. I would like to remove it in next version.
                logBindingUnexpectedFailure(paramNode, e);
            }
        }

        return r;
    }

    @SuppressWarnings("unchecked")
    private static Object bindCollection(Class<?> clazz, Type type, ParamNode paramNode, BindingAnnotations bindingAnnotations) {
        if (clazz.isInterface()) {
            if (clazz.equals(List.class)) {
                clazz = ArrayList.class;
            } else if (clazz.equals(Set.class)) {
                clazz = HashSet.class;
            } else if (clazz.equals(SortedSet.class)) {
                clazz = TreeSet.class;
            } else {
                clazz = ArrayList.class;
            }
        }

        Class componentClass = String.class;
        Type componentType = String.class;
        if (type instanceof ParameterizedType) {
            componentType = ((ParameterizedType) type).getActualTypeArguments()[0];
            if (componentType instanceof ParameterizedType) {
                componentClass = (Class) ((ParameterizedType) componentType).getRawType();
            } else {
                componentClass = (Class) componentType;
            }
        }

        if (paramNode.getAllChildren().isEmpty()) {
            // should use value-array as collection
            String[] values = paramNode.getValues();

            if (values == null) {
                return MISSING;
            }

            if (bindingAnnotations.annotations != null) {
                for (Annotation annotation : bindingAnnotations.annotations) {
                    if (annotation.annotationType().equals(As.class)) {
                        As as = ((As) annotation);
                        String separator = as.value()[0];
                        if (separator != null && !separator.isEmpty()) {
                            values = values[0].split(separator);
                        }
                    }
                }
            }

            Collection<Object> l;
            if (clazz.equals(EnumSet.class)) {
                l = EnumSet.noneOf(componentClass);
            } else {
                l = (Collection<Object>) createNewInstance(clazz);
            }
            boolean hasMissing = false;
            for (String paramNodeValue : values) {
                try {
                    Object value = internalDirectBind(paramNode.getOriginalKey(), bindingAnnotations.annotations, paramNodeValue, componentClass,
                            componentType);
                    if (value == DIRECTBINDING_NO_RESULT) {
                        hasMissing = true;
                    } else {
                        l.add(value);
                    }
                } catch (Exception e) {
                    // Just ignore the exception and continue on the next item
                    logBindingNormalFailure(paramNode, e); // TODO debug or error?
                }
            }
            if (hasMissing && l.size() == 0) {
                return MISSING;
            }
            return l;
        }

        Collection<Object> r = (Collection<Object>) createNewInstance(clazz);

        if (List.class.isAssignableFrom(clazz)) {
            // Must add items at position resolved from each child's key
            List<Object> l = (List<Object>) r;

            // must get all indexes and sort them so we add items in correct order.
            Set<String> indexes = new TreeSet<>((arg0, arg1) -> {
                try {
                    return Integer.parseInt(arg0) - Integer.parseInt(arg1);
                } catch (NumberFormatException e) {
                    return arg0.compareTo(arg1);
                }
            });
            indexes.addAll(paramNode.getAllChildrenKeys());

            // get each value in correct order with index

            int maxIndex = maxCollectionIndex();
            for (String index : indexes) {
                int pos;
                try {
                    pos = Integer.parseInt(index);
                } catch (NumberFormatException nfe) {
                    continue;
                }
                if (pos < 0 || pos > maxIndex) {
                    // Audit B2: drop entries past the configured ceiling rather than
                    // padding the list to size pos+1. Without this, a single param
                    // name `items[10000000]` triggers ~10M l.add(null) calls.
                    continue;
                }
                ParamNode child = paramNode.getChild(index);
                Object childValue = internalBind(child, componentClass, componentType, bindingAnnotations);
                if (childValue != NO_BINDING && childValue != MISSING) {
                    int paddingCount = (l.size() - pos) * -1;
                    if (paddingCount > 0) {
                        for (int p = 0; p < paddingCount; p++) {
                            l.add(null);
                        }
                    }
                    l.add(childValue);
                }
            }

            return l;

        }

        for (ParamNode child : paramNode.getAllChildren()) {
            Object childValue = internalBind(child, componentClass, componentType, bindingAnnotations);
            if (childValue != NO_BINDING && childValue != MISSING) {
                r.add(childValue);
            }
        }

        return r;
    }

    /**
     * Bind a object
     * 
     * @param value
     *            value to bind
     * @param clazz
     *            class of the object
     * @return The binding object
     * @throws Exception
     *             if problem occurred during binding
     */
    public static Object directBind(String value, Class<?> clazz) throws Exception {
        return directBind(null, value, clazz, null);
    }

    /**
     * Bind a object
     * 
     * @param name
     *            name of the object
     * @param annotations
     *            annotation on the object
     * @param value
     *            Value to bind
     * @param clazz
     *            The class of the object
     * 
     * @return The binding object
     * @throws Exception
     *             if problem occurred during binding
     */
    public static Object directBind(String name, Annotation[] annotations, String value, Class<?> clazz) throws Exception {
        return directBind(name, annotations, value, clazz, null);
    }

    /**
     * Bind a object
     * 
     * @param annotations
     *            annotation on the object
     * @param value
     *            value to bind
     * @param clazz
     *            class of the object
     * @param type
     *            type to bind
     * @return The binding object
     * @throws Exception
     *             if problem occurred during binding
     */
    public static Object directBind(Annotation[] annotations, String value, Class<?> clazz, Type type) throws Exception {
        return directBind(null, annotations, value, clazz, type);
    }

    /**
     * This method calls the user's defined binders prior to bind simple type
     * 
     * @param name
     *            name of the object
     * @param annotations
     *            annotation on the object
     * @param value
     *            value to bind
     * @param clazz
     *            class of the object
     * @param type
     *            type to bind
     * @return The binding object
     * @throws Exception
     *             if problem occurred during binding
     */
    public static Object directBind(String name, Annotation[] annotations, String value, Class<?> clazz, Type type) throws Exception {
        // calls the direct binding and returns null if no value could be resolved..
        Object r = internalDirectBind(name, annotations, value, clazz, type);
        if (r == DIRECTBINDING_NO_RESULT) {
            return null;
        } else {
            return r;
        }
    }

    // If internalDirectBind was not able to bind it, it returns a special variable instance: DIRECTBIND_MISSING
    // Needs this because sometimes we need to know if no value was returned..
    private static Object internalDirectBind(String name, Annotation[] annotations, String value, Class<?> clazz, Type type)
            throws Exception {
        boolean nullOrEmpty = value == null || value.isBlank();

        if (annotations != null) {
            for (Annotation annotation : annotations) {
                if (annotation.annotationType().equals(As.class)) {
                    Class<? extends TypeBinder<?>> toInstantiate = ((As) annotation).binder();
                    if (!(toInstantiate.equals(As.DEFAULT.class))) {
                        // Instantiate the binder
                        TypeBinder<?> myInstance = createNewInstance(toInstantiate);
                        return myInstance.bind(name, annotations, value, clazz, type);
                    }
                }
            }
        }

        // application custom types have higher priority. If unable to bind proceed with the next one
        for (Class<TypeBinder<?>> c : Play.classloader.getAssignableClasses(TypeBinder.class)) {
            if (c.isAnnotationPresent(Global.class)) {
                Class<?> forType = (Class<?>) ((ParameterizedType) c.getGenericInterfaces()[0]).getActualTypeArguments()[0];
                if (forType.isAssignableFrom(clazz)) {
                    Object result = createNewInstance(c).bind(name, annotations, value, clazz, type);
                    if (result != null) {
                        return result;
                    }
                }
            }
        }

        // custom types
        for (Class<?> c : supportedTypes.keySet()) {
            if (Logger.isTraceEnabled()) {
                Logger.trace("directBind: value [" + value + "] c [" + c + "] Class [" + clazz + "]");
            }

            if (c.isAssignableFrom(clazz)) {
                if (Logger.isTraceEnabled()) {
                    Logger.trace("directBind: isAssignableFrom is true");
                }
                return supportedTypes.get(c).bind(name, annotations, value, clazz, type);
            }
        }

        // raw String
        if (clazz.equals(String.class)) {
            return value;
        }

        // Handles the case where the model property is a sole character
        if (clazz.equals(Character.class)) {
            return (value == null || value.isEmpty()) ? null : value.charAt(0);
        }

        // Enums
        if (Enum.class.isAssignableFrom(clazz)) {
            return nullOrEmpty ? null : Enum.valueOf((Class<Enum>) clazz, value);
        }

        // Integral primitives accept "5.0" as 5 (web forms commonly post numeric strings
        // with trailing decimals); floating-point types parse the value as-is.
        if (clazz.equals(int.class) || clazz.equals(Integer.class)) {
            return bindIntegral(value, clazz, nullOrEmpty, 0, Integer::parseInt);
        }
        if (clazz.equals(long.class) || clazz.equals(Long.class)) {
            return bindIntegral(value, clazz, nullOrEmpty, 0L, Long::parseLong);
        }
        if (clazz.equals(byte.class) || clazz.equals(Byte.class)) {
            return bindIntegral(value, clazz, nullOrEmpty, (byte) 0, Byte::parseByte);
        }
        if (clazz.equals(short.class) || clazz.equals(Short.class)) {
            return bindIntegral(value, clazz, nullOrEmpty, (short) 0, Short::parseShort);
        }
        if (clazz.equals(float.class) || clazz.equals(Float.class)) {
            return bindNumeric(value, clazz, nullOrEmpty, 0f, Float::parseFloat);
        }
        if (clazz.equals(double.class) || clazz.equals(Double.class)) {
            return bindNumeric(value, clazz, nullOrEmpty, 0d, Double::parseDouble);
        }

        // BigDecimal binding
        if (clazz.equals(BigDecimal.class)) {
            if (nullOrEmpty) return null;
            // Audit B3: reject pathological inputs (huge digit string or `1e2147483647`)
            // before the O(n^2) parser allocates GBs. Throwing NumberFormatException
            // routes to the standard validation-error path.
            if (value.length() > maxNumericLength()) {
                throw new NumberFormatException("BigDecimal input exceeds " + maxNumericLength() + " characters");
            }
            return new BigDecimal(value);
        }

        // BigInteger binding
        if (clazz.equals(BigInteger.class)) {
            if (nullOrEmpty) return null;
            if (value.length() > maxNumericLength()) {
                throw new NumberFormatException("BigInteger input exceeds " + maxNumericLength() + " characters");
            }
            return new BigInteger(value);
        }

        // boolean or Boolean binding
        if (clazz.equals(boolean.class) || clazz.equals(Boolean.class)) {
            if (nullOrEmpty) {
                return clazz.isPrimitive() ? false : null;
            }

            if (value.equals("1") || value.equalsIgnoreCase("on") || value.equalsIgnoreCase("yes")) {
                return true;
            }

            return Boolean.parseBoolean(value);
        }

        return DIRECTBINDING_NO_RESULT;
    }

    /**
     * Bind an integral type (int/long/byte/short or wrapper). Strips a trailing decimal
     * portion so "5.0" parses as 5 — the historical behaviour for HTML form inputs that
     * post numeric strings with implicit precision.
     */
    private static <T> Object bindIntegral(String value, Class<?> clazz, boolean nullOrEmpty,
                                            T primitiveDefault, java.util.function.Function<String, T> parser) {
        if (nullOrEmpty) {
            return clazz.isPrimitive() ? primitiveDefault : null;
        }
        int dot = value.indexOf('.');
        return parser.apply(dot == -1 ? value : value.substring(0, dot));
    }

    /**
     * Bind a floating-point type (float/double or wrapper). Parses as-is.
     */
    private static <T> Object bindNumeric(String value, Class<?> clazz, boolean nullOrEmpty,
                                           T primitiveDefault, java.util.function.Function<String, T> parser) {
        if (nullOrEmpty) {
            return clazz.isPrimitive() ? primitiveDefault : null;
        }
        return parser.apply(value);
    }
}
