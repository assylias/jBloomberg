package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.SecurityError;
import org.jspecify.annotations.Nullable;

/**
 * What Bloomberg said went wrong, before it is attached to a security or a field.
 */
record ErrorInfo(String category, @Nullable String subcategory, int code, String message) {

    SecurityError forSecurity(String security) {
        return new SecurityError(security, category, subcategory, code, message);
    }

    FieldError forField(String security, Field<?> field) {
        return new FieldError(security, field, category, subcategory, code, message);
    }

    RequestException refusal() {
        return new RequestException(category, subcategory, code, message);
    }

    /**
     * The rendering the 3.x API used in exception messages, kept so that operators recognise it in logs; a missing
     * subcategory is left out.
     */
    @Override
    public String toString() {
        return category + (subcategory == null || subcategory.isEmpty() ? "" : " - " + subcategory) + " - " + message;
    }
}
