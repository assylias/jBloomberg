package com.assylias.jbloomberg.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Applies an override to the Bloomberg field that a record component maps to, written {@code "KEY=VALUE"}, e.g.
 * {@code @Overriding("BEST_FPERIOD_OVERRIDE=1FY")}. An override is a field mnemonic and a value that change how
 * Bloomberg calculates a field: here, the fiscal period of an estimate. Repeat the annotation for several overrides on
 * one component.
 * <p>
 * The string splits at the first {@code =}. The key before it is normalised as a field name is. The value after it is
 * sent as written, and may itself hold {@code =}.
 * <p>
 * As with {@link Field#override(String, String)}, Bloomberg applies overrides to a whole request. Each set of overrides
 * in a record therefore costs one more request. A key that the request also overrides with another value makes the
 * call throw an {@link IllegalArgumentException}.
 * <p>
 * Bloomberg checks little. Only a key it does not know fails the request, with a {@link RequestException}. A key that
 * does not apply to the security, or that is not an override at all, is ignored with no error. A value Bloomberg
 * cannot read, such as {@code BEST_FPERIOD_OVERRIDE=ZZZ}, makes the component's field disappear from the answer with
 * no error, so it reads as a field with no data.
 * <p>
 * A string with no {@code =}, or with no key before it, makes the first call that maps the record throw an
 * {@link IllegalArgumentException} naming the record and the component.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.RECORD_COMPONENT)
@Repeatable(Overriding.List.class)
public @interface Overriding {

    /**
     * Returns the override.
     *
     * @return the override, {@code "KEY=VALUE"}
     */
    String value();

    /**
     * Holds the {@link Overriding} annotations of a component that has several. The compiler creates it when the
     * annotation is repeated.
     */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.RECORD_COMPONENT)
    @interface List {
        /**
         * Returns the annotations held.
         *
         * @return the {@link Overriding} annotations, in the order they are written
         */
        Overriding[] value();
    }
}
