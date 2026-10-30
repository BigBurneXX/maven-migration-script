package maven4migrate.util;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a field, parameter, return value or record component that may be {@code null}.
 *
 * <p>Everything that is not annotated is non-null. The annotation is defined in this project (instead of using
 * JSpecify or JSR-305) because the shipped script must compile with nothing but a JDK. NullAway recognises any
 * annotation whose simple name is {@code Nullable}, so the null checker still understands it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.LOCAL_VARIABLE})
public @interface Nullable {}
