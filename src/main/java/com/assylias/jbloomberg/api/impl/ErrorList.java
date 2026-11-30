package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.DataError;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;

/**
 * The errors of a response, in the order they were reported, each once, and indexed by security.
 * <p>
 * Bloomberg repeats an error once per request a call sends, so a security error comes back once per override group:
 * an error equal to one already reported is the same fact and is not added again. Finding a security's errors costs
 * that security's errors, not the whole list's, which a call over thousands of securities reads once per security.
 */
final class ErrorList extends AbstractList<DataError> implements RandomAccess {

    private final List<DataError> errors = new ArrayList<>();
    private final Set<DataError> seen = new HashSet<>();
    private final Map<String, List<DataError>> bySecurity = new HashMap<>();

    @Override
    public boolean add(DataError error) {
        if (!seen.add(error)) return false;
        errors.add(error);
        bySecurity.computeIfAbsent(error.security(), s -> new ArrayList<>(1)).add(error);
        return true;
    }

    /**
     * Replaces an error with another of the same security, such as the same error concerning one more date.
     */
    @Override
    public DataError set(int index, DataError error) {
        DataError old = errors.set(index, error);
        seen.remove(old);
        seen.add(error);
        List<DataError> ofSecurity = Objects.requireNonNull(bySecurity.get(old.security()));
        ofSecurity.set(ofSecurity.indexOf(old), error);
        return old;
    }

    @Override
    public DataError get(int index) {
        return errors.get(index);
    }

    @Override
    public int size() {
        return errors.size();
    }

    /**
     * The errors of one security, in the order they were reported.
     */
    List<DataError> of(String security) {
        return bySecurity.getOrDefault(security, List.of());
    }
}
