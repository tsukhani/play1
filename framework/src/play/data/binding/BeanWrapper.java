package play.data.binding;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

import play.Logger;
import play.Play;
import play.classloading.enhancers.PropertiesEnhancer.PlayPropertyAccessor;
import play.exceptions.UnexpectedException;

/**
 * Parameters map to POJO binder.
 */
public class BeanWrapper {

    static final int notwritableField = Modifier.FINAL | Modifier.NATIVE | Modifier.STATIC;
    static final int notaccessibleMethod = Modifier.NATIVE | Modifier.STATIC;

    /**
     * Audit B1 (partial): names of properties that the framework refuses to bind from
     * HTTP request parameters under any circumstance. These are reflective entry
     * points (Spring4Shell-style) that have no legitimate binding use case — letting
     * a request set them risks classloader / protection-domain pivots.
     *
     * <p>Applications that still need to defend against mass-assignment of
     * <em>application-specific</em> sensitive fields (e.g. {@code id}, {@code role},
     * {@code isAdmin}) should annotate those fields with {@code @NoBinding} or set
     * {@code play.data.binding.deniedFields} (comma-separated) to extend this list at
     * runtime, or set {@code play.data.binding.requireBindable} so that only fields
     * marked {@link Bindable} are bound (PF-271).
     */
    private static final Set<String> RESERVED_DENIED_FIELDS = Set.of(
        "class", "classLoader", "protectionDomain", "module"
    );

    private static Set<String> deniedFields() {
        Set<String> denied = new HashSet<>(RESERVED_DENIED_FIELDS);
        if (Play.configuration != null) {
            String extra = Play.configuration.getProperty("play.data.binding.deniedFields", "");
            for (String name : extra.split(",")) {
                String trimmed = name.trim();
                if (!trimmed.isEmpty()) {
                    denied.add(trimmed);
                }
            }
        }
        return denied;
    }

    /**
     * a cache for our properties and setters
     */
    private final Map<String, Property> wrappers = new HashMap<>();

    private final Class<?> beanClass;

    public BeanWrapper(Class<?> forClass) {
        if (Logger.isTraceEnabled()) {
            Logger.trace("Bean wrapper for class %s", forClass.getName());
        }

        this.beanClass = forClass;
        boolean isScala = false;
        for (Class<?> intf : forClass.getInterfaces()) {
            if ("scala.ScalaObject".equals(intf.getName())) {
                isScala = true;
                break;
            }
        }

        registerSetters(forClass, isScala);
        if(isScala) {
            registerAllFields(forClass);
        } else {
            registerFields(forClass);
        }
    }

    public Collection<Property> getWrappers() {
        return wrappers.values();
    }

    /**
     * @param name a property name
     * @return whether the property exists here and is {@link Bindable} (PF-271)
     */
    public boolean isBindable(String name) {
        Property prop = wrappers.get(name);
        return prop != null && prop.isBindable();
    }

    public void set(String name, Object instance, Object value) {
        Property prop = wrappers.get(name);
        if (prop != null) {
            prop.setValue(instance, value);
            return;
        }
        String message = String.format("Can't find property with name '%s' on class %s", name, instance.getClass().getName());
        Logger.warn(message);
        throw new UnexpectedException(message);

    }

    private boolean isSetter(Method method) {
        return (!method.isAnnotationPresent(PlayPropertyAccessor.class) && method.getName().startsWith("set") && method.getName().length() > 3 && method.getParameterTypes().length == 1 && (method.getModifiers() & notaccessibleMethod) == 0);
    }

    private boolean isScalaSetter(Method method) {
        return (!method.isAnnotationPresent(PlayPropertyAccessor.class) && method.getName().endsWith("_$eq") && method.getParameterTypes().length == 1 && (method.getModifiers() & notaccessibleMethod) == 0);
    }

    protected Object newBeanInstance() throws InstantiationException, IllegalAccessException, NoSuchMethodException, InvocationTargetException {
        Constructor<?> constructor = beanClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    private void registerFields(Class<?> clazz) {
        // recursive stop condition
        if (clazz == Object.class) {
            return;
        }
        Set<String> denied = deniedFields();
        Field[] fields = clazz.getFields();
        for (Field field : fields) {
            if (wrappers.containsKey(field.getName())) {
                continue;
            }
            if ((field.getModifiers() & notwritableField) != 0) {
                continue;
            }
            if (denied.contains(field.getName())) {
                continue;
            }
            Property w = new Property(field);
            wrappers.put(field.getName(), w);
        }
        registerFields(clazz.getSuperclass());
    }

    private void registerAllFields(Class<?> clazz) {
        // recursive stop condition
        if (clazz == Object.class) {
            return;
        }
        Field[] fields = clazz.getDeclaredFields();
        for (Field field : fields) {
            if (wrappers.containsKey(field.getName())) {
                continue;
            }
            /*if ((field.getModifiers() & notwritableField) != 0) {
                continue;
            }*/
            field.setAccessible(true);
            Property w = new Property(field);
            wrappers.put(field.getName(), w);
        }
        registerAllFields(clazz.getSuperclass());
    }

    private void registerSetters(Class<?> clazz, boolean isScala) {
        if (clazz == Object.class) {
            return;
            // deep walk (superclass first)
        }
        registerSetters(clazz.getSuperclass(), isScala);

        Set<String> denied = deniedFields();
        Method[] methods = clazz.getDeclaredMethods();
        for (Method method : methods) {
            String propertyname;
            if (isScala) {
                if (!isScalaSetter(method)) {
                    continue;
                }
                propertyname = method.getName().substring(0, method.getName().length() - 4);
            } else {
                if (!isSetter(method)) {
                    continue;
                }
                propertyname = method.getName().substring(3, 4).toLowerCase() + method.getName().substring(4);
            }
            if (denied.contains(propertyname)) {
                continue;
            }
            Property wrapper = new Property(propertyname, method, beanClass);
            wrappers.put(propertyname, wrapper);
        }
    }

    public static class Property {

        private final Annotation[] annotations;
        private final Class<?> type;
        private final Type genericType;
        private final String name;
        private Method setter;
        private Field field;
        private String[] profiles;
        private final boolean bindable;

        Property(String propertyName, Method setterMethod, Class<?> beanClass) {
            name = propertyName;
            setter = setterMethod;
            type = setter.getParameterTypes()[0];
            annotations = setter.getAnnotations();
            genericType = setter.getGenericParameterTypes()[0];
            bindable = BindableFields.isBindable(setter, propertyName, beanClass);
            setProfiles(this.annotations);
        }

        Property(Field field) {
            this.field = field;
            this.field.setAccessible(true);
            name = field.getName();
            type = field.getType();
            annotations = field.getAnnotations();
            genericType = field.getGenericType();
            bindable = BindableFields.isBindable(field);
            setProfiles(this.annotations);
        }

        /**
         * @return whether this property is {@link Bindable}, which matters only while
         *         {@code play.data.binding.requireBindable} is true (PF-271)
         */
        public boolean isBindable() {
            return bindable;
        }

        Class<?> getDeclaringClass() {
            return setter != null ? setter.getDeclaringClass() : field.getDeclaringClass();
        }

        public void setProfiles(Annotation[] annotations) {
            if (annotations != null) {
                for (Annotation annotation : annotations) {
                    if (annotation.annotationType().equals(NoBinding.class)) {
                        NoBinding as = ((NoBinding) annotation);
                        profiles = as.value();
                    }
                }
            }
        }

        public void setValue(Object instance, Object value) {
            try {
                if (setter != null) {
                    if (Logger.isTraceEnabled()) {
                        Logger.trace("invoke setter %s on %s with value %s", setter, instance, value);
                    }

                    setter.invoke(instance, value);
                    return;
                } else {
                    if (Logger.isTraceEnabled()) {
                        Logger.trace("field.set(%s, %s)", instance, value);
                    }

                    field.set(instance, value);
                }

            } catch (Exception ex) {
                Logger.warn(ex, "ERROR in BeanWrapper when setting property %s value is %s (%s)", name, value, value == null ? null : value.getClass());
                throw new UnexpectedException(ex);
            }
        }

        String getName() {
            return name;
        }

        Class<?> getType() {
            return type;
        }

        Type getGenericType() {
            return genericType;
        }

        Annotation[] getAnnotations() {
            return annotations;
        }

        @Override
        public String toString() {
            return type + "." + name;
        }
    }

    public Object bind(String name, Type type, Map<String, String[]> params, String prefix, Annotation[] annotations) throws Exception {
        Object instance = newBeanInstance();
        return bind(name, type, params, prefix, instance, annotations);
    }

    public Object bind(String name, Type type, Map<String, String[]> params, String prefix, Object instance, Annotation[] annotations) throws Exception {
        RootParamNode paramNode = RootParamNode.convert( params);
        // when looking at the old code in BeanBinder and Binder.bindInternal, I
        // think it is correct to use 'name+prefix'
        Binder.bindBean( paramNode.getChild(name+prefix), instance, annotations);
        return instance;
    }
}
