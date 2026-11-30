package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

/**
 * An error for a whole security, for example {@code BAD_SEC} for an unknown ticker, or {@code NO_AUTH} for a security
 * the user is not entitled to.
 * <p>
 * Two categories are the library's own:
 * <ul>
 *   <li>{@code BAD_RESPONSE}: the record's constructor refused the security's values. The message is the
 *       constructor's.</li>
 *   <li>{@code NO_DATA}: Bloomberg's answer holds neither data nor an error for a security that was requested. This is
 *       rare. Bloomberg answers every security it is sent, spelt exactly as it was sent: an unknown one with
 *       {@code BAD_SEC}, and one without data in the range with an empty series. Code that reads every
 *       {@code SecurityError} as an unknown ticker should still test {@link #category()}.</li>
 * </ul>
 *
 * @param security    the security, as it was requested
 * @param category    the error category, such as {@code BAD_SEC}
 * @param subcategory the error subcategory, or null when there is none
 * @param code        Bloomberg's error code, or 0 when there is none
 * @param message     the error message
 */
public record SecurityError(String security, String category, @Nullable String subcategory, int code, String message) implements DataError {
}
