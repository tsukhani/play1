package play.data.binding;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import play.Logger;
import play.Play;
import play.utils.PlayThreadLocal;

/**
 * PF-271: what binding may set when {@value #KEY} is true. Off by default: with the key false or
 * unset, binding sets every public field and setter, as it always has.
 *
 * <p>With it on, {@link Binder} sets a property only when it is {@link Bindable}: the field or
 * setter carries the annotation, a setter's field of the same name does, or the class that
 * declares it does. {@code GenericModel.edit} applies the same rule to an entity's relations.
 * Trusted data, the YAML that {@code Fixtures} loads, binds through {@link #trusted} with every
 * property settable. In DEV a refused property is logged once, so that an application turning
 * the key on sees which fields stopped updating; in PROD nothing is logged, so that requests
 * cannot fill the log.
 */
public final class BindableFields {

    /**
     * Read trimmed and without regard to letter case, as {@code ConfigRequirements} checks it:
     * any value but {@code true} or {@code false} stops the start.
     */
    public static final String KEY = "play.data.binding.requireBindable";

    private static final ThreadLocal<Boolean> TRUSTED = PlayThreadLocal.withInitial(() -> Boolean.FALSE);

    /** The properties a DEV warning has named, as bound class and name, each named once. */
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private BindableFields() {
    }

    /**
     * @return true when {@value #KEY} is true and this thread is not binding trusted data, so
     *         that only {@link Bindable} properties may be set
     */
    public static boolean required() {
        if (TRUSTED.get()) {
            return false;
        }
        return Play.configuration != null
                && "true".equalsIgnoreCase(Play.configuration.getProperty(KEY, "").trim());
    }

    /**
     * Run a binding of trusted data, such as fixtures, with every property settable whatever
     * {@value #KEY} says. The thread's previous state is put back when it returns.
     *
     * @param binding the binding to run
     * @param <T> what it returns
     * @return what the binding returned
     */
    public static <T> T trusted(Supplier<T> binding) {
        Boolean previous = TRUSTED.get();
        TRUSTED.set(Boolean.TRUE);
        try {
            return binding.get();
        } finally {
            TRUSTED.set(previous);
        }
    }

    static boolean isBindable(Field field) {
        return field.isAnnotationPresent(Bindable.class) || field.getDeclaringClass().isAnnotationPresent(Bindable.class);
    }

    /**
     * A setter is bindable when it, its declaring class, or the field of the same name is: an
     * application often marks the field and writes a setter for it. The field is looked for in
     * the declared fields rather than with {@code getDeclaredField}, whose exception for every
     * class without it would be paid on each request: {@code GenericModel.edit} wraps the entity
     * anew every time.
     */
    static boolean isBindable(Method setter, String property, Class<?> beanClass) {
        if (setter.isAnnotationPresent(Bindable.class) || setter.getDeclaringClass().isAnnotationPresent(Bindable.class)) {
            return true;
        }
        for (Class<?> c = beanClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (field.getName().equals(property)) {
                    return isBindable(field);
                }
            }
        }
        return false;
    }

    /**
     * @param beanClass the class of the object being bound
     * @param property the property of it that a request parameter names
     * @param named the parameter that names it
     * @return whether binding may set the property; in DEV a refusal is logged once per class
     *         and property, naming the class that declares an inherited one
     */
    static boolean allows(Class<?> beanClass, BeanWrapper.Property property, ParamNode named) {
        if (property.isBindable() || !required()) {
            return true;
        }
        if (Play.mode != null && Play.mode.isDev() && WARNED.add(beanClass.getName() + "." + property.getName())) {
            Class<?> declaring = property.getDeclaringClass();
            Logger.warn("Request parameter %s was not bound: %s.%s%s is not @Bindable and %s is true; mark it @Bindable if a request may set it",
                    named.getOriginalKey(), beanClass.getName(), property.getName(),
                    declaring == beanClass ? "" : " (declared in " + declaring.getName() + ")", KEY);
        }
        return false;
    }
}
