package play.data.binding;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks what a request may set when {@code play.data.binding.requireBindable} is true (PF-271).
 * Binding then sets only a field or setter marked {@code @Bindable}, or one declared by a class
 * marked {@code @Bindable}; any other keeps its value even when a request names it. Fields a
 * class inherits follow the annotations of the class that declares them.
 *
 * <p>With the key false, the default, binding sets every public field and setter as it always
 * has and this annotation has no effect. {@link NoBinding} and
 * {@code play.data.binding.deniedFields} win over it either way.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.TYPE})
public @interface Bindable {
}
