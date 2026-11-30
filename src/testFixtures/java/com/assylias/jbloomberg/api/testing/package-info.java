/**
 * Test doubles for code that uses {@link com.assylias.jbloomberg.api}, so that it can be unit tested without a
 * Bloomberg terminal.
 * <p>
 * {@link com.assylias.jbloomberg.api.testing.FakeBloombergSession} is a
 * {@link com.assylias.jbloomberg.api.BloombergSession} that answers with the values a test scripted. It is the
 * library's own session, fed with Bloomberg answers recorded on a real terminal into which those values are written.
 */
@NullMarked
package com.assylias.jbloomberg.api.testing;

import org.jspecify.annotations.NullMarked;
