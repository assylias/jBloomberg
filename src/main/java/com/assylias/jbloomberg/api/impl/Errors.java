package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.InvalidConversionException;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.NotFoundException;
import org.jspecify.annotations.Nullable;

/**
 * Reads Bloomberg's error elements. They all have the same shape — category, subcategory, code, message — but not the
 * same spelling: a request or security error calls the text {@code message} and the code {@code code}, a subscription
 * failure calls them {@code description} and {@code errorCode}. Both are read here so the rest of the library sees one
 * structure.
 */
final class Errors {

    private static final Name CATEGORY = Name.getName("category");
    private static final Name SUBCATEGORY = Name.getName("subcategory");
    private static final Name CODE = Name.getName("code");
    private static final Name ERROR_CODE = Name.getName("errorCode");
    private static final Name MESSAGE = Name.getName("message");
    private static final Name DESCRIPTION = Name.getName("description");
    private static final Name SOURCE = Name.getName("source");

    private Errors() {
    }

    /**
     * What Bloomberg said went wrong, whatever the spelling of the element.
     */
    static ErrorInfo of(Element errorInfo) {
        return new ErrorInfo(string(errorInfo, CATEGORY, ""),
                stringOrNull(errorInfo, SUBCATEGORY),
                integer(errorInfo, CODE, integer(errorInfo, ERROR_CODE, 0)),
                string(errorInfo, MESSAGE, string(errorInfo, DESCRIPTION, oneLine(errorInfo))));
    }

    /**
     * An element as one line of text, for a log or an exception message.
     */
    static String oneLine(Element element) {
        return element.toString().replaceAll("\\s+", " ").trim();
    }

    /**
     * The part of Bloomberg an error came from. Only the reason of a session status message names one; every other
     * error element leaves it out, and then it is empty.
     */
    static String source(Element errorInfo) {
        return string(errorInfo, SOURCE, "");
    }

    private static String string(Element element, Name name, String fallback) {
        String value = stringOrNull(element, name);
        return value == null ? fallback : value;
    }

    private static @Nullable String stringOrNull(Element element, Name name) {
        try {
            return element.hasElement(name, true) ? element.getElementAsString(name) : null;
        } catch (NotFoundException | InvalidConversionException e) {
            return null;
        }
    }

    private static int integer(Element element, Name name, int fallback) {
        try {
            return element.hasElement(name, true) ? element.getElementAsInt32(name) : fallback;
        } catch (NotFoundException | InvalidConversionException e) {
            return fallback;
        }
    }
}
