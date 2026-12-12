package com.assylias.jbloomberg.api.impl;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A test whose input no recording carries, and why.
 * <p>
 * The label is required of a test that builds a response with {@link Invented}, that asks {@link FakeTerminal} for a
 * message of the double's own making, or that leaves out or repeats a whole entry of a recorded response through a
 * {@link Substitution}; it says why, on the method or on the class, in plain English. Those tests are of two kinds:
 * an exchange a desktop terminal cannot produce at all, and a policy test for input Bloomberg has never sent.
 * <p>
 * The label does not list every shape a terminal never sent. The tests of the doubles' own machinery, named in
 * {@link Invented}, build trees without it because a tree is their subject; a test that changes a recorded value
 * through a {@link Substitution} needs none, though the value may be one Bloomberg never sends; and tests that read
 * a single element, such as those of the value converter, stand in for an element without going through either.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
@interface Unrecorded {

    /**
     * Why this test is not answered from a recording.
     */
    String value();
}
