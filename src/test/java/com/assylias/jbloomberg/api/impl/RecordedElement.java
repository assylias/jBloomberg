package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Constant;
import com.bloomberglp.blpapi.ConstantsList;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.InvalidConversionException;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.NotFoundException;
import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.SchemaElementDefinition;
import com.bloomberglp.blpapi.SchemaTypeDefinition;
import org.jspecify.annotations.Nullable;

import java.io.OutputStream;
import java.io.Writer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A Bloomberg element built in code, for the tests of the recording format and of the sanitiser: a tree whose every
 * node, null sequences and null arrays included, is chosen by the test, which blpapi's {@code TestUtil} cannot
 * build. Nothing the doubles deliver to the library is made of these.
 * <p>
 * Three kinds, as in blpapi. A scalar carries one datatype and one value, or no value when it is null. A sequence
 * carries named children in the order they were added, and so does a choice, which is a sequence of which Bloomberg
 * sent one child. An array carries values, each an element named like the
 * array: sequences for an array of {@code SEQUENCE}, scalars for an array of a scalar datatype such as a request's
 * {@code fields}. A sequence or an array Bloomberg sent as null carries nothing at all: it keeps its datatype,
 * answers {@link #isNull()} true, has no children and no values, and its parent answers
 * {@link #hasElement(String, boolean)} false for it.
 * The accessors the library reads follow blpapi's conversion rules and error messages; every other
 * method throws {@link UnsupportedOperationException} naming itself, so a read the recording cannot answer fails
 * instead of returning a default. {@link #toString()} renders what a real element prints, which is what the
 * last-resort branch of {@link Values#of} sees: {@code name = value} on a line of its own, never the bare value.
 */
@SuppressWarnings("deprecation")
final class RecordedElement extends Element {

    private enum Kind { SCALAR, SEQUENCE, ARRAY }

    private static final String INDENT = "    ";

    private final Name name;
    private final Schema.Datatype datatype;
    private final Kind kind;
    private final boolean isNull;
    private final @Nullable Object value;
    private final Map<String, RecordedElement> children;
    private final List<RecordedElement> values;

    private RecordedElement(String name, Schema.Datatype datatype, Kind kind, boolean isNull,
                            @Nullable Object value) {
        this.name = Name.getName(name);
        this.datatype = datatype;
        this.kind = kind;
        this.isNull = isNull;
        this.value = value;
        this.children = kind == Kind.SEQUENCE && !isNull ? new LinkedHashMap<>() : Map.of();
        this.values = kind == Kind.ARRAY && !isNull ? new ArrayList<>() : List.of();
    }

    // ---- building -------------------------------------------------------------------------------------------------

    static RecordedElement string(String name, String value) {
        return scalar(name, Schema.Datatype.STRING, value);
    }

    /**
     * An enumeration, e.g. a tick's {@code type}: the constant is what {@code getValueAsString()} and
     * {@code getValueAsName()} answer.
     */
    static RecordedElement enumeration(String name, String constant) {
        return scalar(name, Schema.Datatype.ENUMERATION, constant);
    }

    static RecordedElement float64(String name, double value) {
        return scalar(name, Schema.Datatype.FLOAT64, value);
    }

    static RecordedElement float32(String name, float value) {
        return scalar(name, Schema.Datatype.FLOAT32, value);
    }

    static RecordedElement int32(String name, int value) {
        return scalar(name, Schema.Datatype.INT32, value);
    }

    static RecordedElement int64(String name, long value) {
        return scalar(name, Schema.Datatype.INT64, value);
    }

    static RecordedElement bool(String name, boolean value) {
        return scalar(name, Schema.Datatype.BOOL, value);
    }

    static RecordedElement character(String name, char value) {
        return scalar(name, Schema.Datatype.CHAR, value);
    }

    /**
     * A DATE, TIME or DATETIME keeps the {@code Datetime} as given, including which parts it has: Bloomberg sends
     * dates typed as times and the library reads the parts, not the declared datatype.
     */
    static RecordedElement date(String name, Datetime value) {
        return scalar(name, Schema.Datatype.DATE, new Datetime(value));
    }

    static RecordedElement time(String name, Datetime value) {
        return scalar(name, Schema.Datatype.TIME, new Datetime(value));
    }

    static RecordedElement datetime(String name, Datetime value) {
        return scalar(name, Schema.Datatype.DATETIME, new Datetime(value));
    }

    /**
     * A scalar with no value, as a subscription message carries for every field the update did not touch.
     */
    static RecordedElement nullValue(String name, Schema.Datatype datatype) {
        if (datatype == Schema.Datatype.SEQUENCE || datatype == Schema.Datatype.CHOICE) {
            throw new IllegalArgumentException("A null value must have a scalar datatype, not " + datatype);
        }
        return scalar(name, datatype, null);
    }

    private static RecordedElement scalar(String name, Schema.Datatype datatype, @Nullable Object value) {
        return new RecordedElement(name, datatype, Kind.SCALAR, value == null, value);
    }

    /**
     * An element with named children, e.g. a {@code securityData} block. Add them with {@link #with}.
     */
    static RecordedElement sequence(String name) {
        return new RecordedElement(name, Schema.Datatype.SEQUENCE, Kind.SEQUENCE, false, null);
    }

    /**
     * An element with named children whose type is a choice, which is what the body of a response is: of the children
     * the schema allows, the one Bloomberg sent. It is read exactly as a sequence is. Add the child with {@link #with}.
     */
    static RecordedElement choice(String name) {
        return new RecordedElement(name, Schema.Datatype.CHOICE, Kind.SEQUENCE, false, null);
    }

    /**
     * A sequence or a choice with nothing in it, as the market data service sends for a part it has none of: it has
     * no children, and nothing can be added to it.
     */
    static RecordedElement nullSequence(String name, Schema.Datatype datatype) {
        if (datatype != Schema.Datatype.SEQUENCE && datatype != Schema.Datatype.CHOICE) {
            throw new IllegalArgumentException("A null sequence must have datatype SEQUENCE or CHOICE, not "
                    + datatype);
        }
        return new RecordedElement(name, datatype, Kind.SEQUENCE, true, null);
    }

    /**
     * An array with nothing in it: it has the datatype its values would have, no values, and nothing can be added
     * to it.
     */
    static RecordedElement nullArray(String name, Schema.Datatype datatype) {
        return new RecordedElement(name, datatype, Kind.ARRAY, true, null);
    }

    /**
     * An array of sequences, e.g. a {@code fieldExceptions} list. Add them with {@link #add}.
     */
    static RecordedElement array(String name) {
        return array(name, Schema.Datatype.SEQUENCE);
    }

    /**
     * An array of values of the given datatype, e.g. an {@code eidData} list of INT32 or a request's {@code fields}
     * of STRING. Add them with {@link #add}.
     */
    static RecordedElement array(String name, Schema.Datatype datatype) {
        return new RecordedElement(name, datatype, Kind.ARRAY, false, null);
    }

    /**
     * Adds a child to a sequence, replacing any child of the same name.
     */
    RecordedElement with(RecordedElement child) {
        put(child);
        return this;
    }

    /**
     * Adds a value to an array. The value must have the array's datatype.
     */
    RecordedElement add(RecordedElement value) {
        if (kind != Kind.ARRAY || isNull) throw new IllegalStateException("Cannot add a value to " + describe());
        if (value.datatype != datatype || value.isArray() || value.isNull()) {
            throw new IllegalArgumentException("Cannot add " + value.describe() + " to " + describe());
        }
        values.add(value);
        return this;
    }

    private void put(RecordedElement child) {
        if (kind != Kind.SEQUENCE || isNull) throw new IllegalStateException("Cannot add a child to " + describe());
        children.put(child.name.toString(), child);
    }

    private String describe() {
        String prefix = isNull ? "null " : "";
        return switch (kind) {
            case SCALAR -> prefix + datatype + " " + name;
            case SEQUENCE -> prefix + "sequence " + name;
            case ARRAY -> prefix + name + ", an array of " + datatype;
        };
    }

    // ---- shape ----------------------------------------------------------------------------------------------------

    @Override
    public Name name() {
        return name;
    }

    @Override
    public Schema.Datatype datatype() {
        return datatype;
    }

    @Override
    public boolean isArray() {
        return kind == Kind.ARRAY;
    }

    @Override
    public boolean isNull() {
        return isNull;
    }

    @Override
    public int numValues() {
        if (isNull) return 0;
        return kind == Kind.ARRAY ? values.size() : 1;
    }

    @Override
    public int numElements() {
        return children.size();
    }

    // ---- children of a sequence -----------------------------------------------------------------------------------

    @Override
    public boolean hasElement(String name) {
        return hasElement(name, false);
    }

    @Override
    public boolean hasElement(Name name) {
        return hasElement(name.toString(), false);
    }

    @Override
    public boolean hasElement(Name name, boolean excludeNullElements) {
        return hasElement(name.toString(), excludeNullElements);
    }

    @Override
    public boolean hasElement(String name, boolean excludeNullElements) {
        RecordedElement child = children.get(name);
        return child != null && !(excludeNullElements && child.isNull());
    }

    @Override
    public Element getElement(int index) {
        if (kind != Kind.SEQUENCE) throw new UnsupportedOperationException("Not a sequence or choice type: " + name);
        if (index < 0 || index >= children.size()) {
            throw new NotFoundException("No element found at position: " + index + " Num elements = " + children.size());
        }
        return List.copyOf(children.values()).get(index);
    }

    @Override
    public Element getElement(Name name) {
        return child(name.toString());
    }

    @Override
    public Element getElement(String name) {
        return child(name);
    }

    @Override
    public String getElementAsString(Name name) {
        return child(name.toString()).getValueAsString();
    }

    @Override
    public String getElementAsString(String name) {
        return child(name).getValueAsString();
    }

    @Override
    public int getElementAsInt32(Name name) {
        return child(name.toString()).getValueAsInt32();
    }

    @Override
    public int getElementAsInt32(String name) {
        return child(name).getValueAsInt32();
    }

    private RecordedElement child(String name) {
        RecordedElement child = children.get(name);
        if (child == null) throw new NotFoundException(name + " not found in: " + this.name);
        return child;
    }

    // ---- values ---------------------------------------------------------------------------------------------------

    @Override
    public Element getValueAsElement() {
        return getValueAsElement(0);
    }

    @Override
    public Element getValueAsElement(int index) {
        return valueAt(index).asElement();
    }

    @Override
    public boolean getValueAsBool() {
        return getValueAsBool(0);
    }

    @Override
    public boolean getValueAsBool(int index) {
        return valueAt(index).asBool();
    }

    @Override
    public char getValueAsChar() {
        return getValueAsChar(0);
    }

    @Override
    public char getValueAsChar(int index) {
        return valueAt(index).asChar();
    }

    @Override
    public int getValueAsInt32() {
        return getValueAsInt32(0);
    }

    @Override
    public int getValueAsInt32(int index) {
        return valueAt(index).asInt32();
    }

    @Override
    public long getValueAsInt64() {
        return getValueAsInt64(0);
    }

    @Override
    public long getValueAsInt64(int index) {
        return valueAt(index).asInt64();
    }

    @Override
    public float getValueAsFloat32() {
        return getValueAsFloat32(0);
    }

    @Override
    public float getValueAsFloat32(int index) {
        return valueAt(index).asFloat32();
    }

    @Override
    public double getValueAsFloat64() {
        return getValueAsFloat64(0);
    }

    @Override
    public double getValueAsFloat64(int index) {
        return valueAt(index).asFloat64();
    }

    @Override
    public String getValueAsString() {
        return getValueAsString(0);
    }

    @Override
    public String getValueAsString(int index) {
        return valueAt(index).asString();
    }

    @Override
    public Datetime getValueAsDatetime() {
        return getValueAsDatetime(0);
    }

    @Override
    public Datetime getValueAsDatetime(int index) {
        return valueAt(index).asDatetime();
    }

    @Override
    public Name getValueAsName() {
        return getValueAsName(0);
    }

    @Override
    public Name getValueAsName(int index) {
        return valueAt(index).asName();
    }

    /**
     * The element holding the index-th value: a value of an array, or this element for a scalar or a sequence.
     */
    private RecordedElement valueAt(int index) {
        if (index < 0 || index >= numValues()) {
            throw new IndexOutOfBoundsException("Invalid index: " + index + " numValues = " + numValues());
        }
        return kind == Kind.ARRAY ? values.get(index) : this;
    }

    // ---- conversions, as blpapi allows them -----------------------------------------------------------------------

    private Element asElement() {
        if (kind == Kind.SEQUENCE) return this;
        throw cannotConvert("Element");
    }

    private boolean asBool() {
        if (datatype == Schema.Datatype.BOOL) return (Boolean) value;
        if (datatype == Schema.Datatype.CHAR) {
            char c = (Character) value;
            if ("yYtT".indexOf(c) >= 0) return true;
            if ("nNfF".indexOf(c) >= 0) return false;
        }
        throw cannotConvert("Bool");
    }

    private char asChar() {
        if (datatype == Schema.Datatype.CHAR) return (Character) value;
        if (datatype == Schema.Datatype.BOOL) return (Boolean) value ? 'T' : 'F';
        throw cannotConvert("Char");
    }

    private int asInt32() {
        if (datatype == Schema.Datatype.INT32) return (Integer) value;
        if (datatype == Schema.Datatype.CHAR) return (Character) value;
        if (datatype == Schema.Datatype.FLOAT32 || datatype == Schema.Datatype.FLOAT64) {
            double d = ((Number) value).doubleValue();
            if (d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) return (int) d;
        }
        throw cannotConvert("Int32");
    }

    private long asInt64() {
        if (datatype == Schema.Datatype.CHAR) return (Character) value;
        if (datatype == Schema.Datatype.INT32 || datatype == Schema.Datatype.INT64
                || datatype == Schema.Datatype.FLOAT32 || datatype == Schema.Datatype.FLOAT64) {
            return ((Number) value).longValue();
        }
        throw cannotConvert("Int64");
    }

    private float asFloat32() {
        if (datatype == Schema.Datatype.CHAR) return (Character) value;
        if (datatype == Schema.Datatype.INT32 || datatype == Schema.Datatype.FLOAT32) {
            return ((Number) value).floatValue();
        }
        throw cannotConvert("Float32");
    }

    private double asFloat64() {
        if (datatype == Schema.Datatype.CHAR) return (Character) value;
        if (datatype == Schema.Datatype.INT32 || datatype == Schema.Datatype.INT64
                || datatype == Schema.Datatype.FLOAT32 || datatype == Schema.Datatype.FLOAT64) {
            return ((Number) value).doubleValue();
        }
        throw cannotConvert("Float64");
    }

    private String asString() {
        if (kind == Kind.SCALAR) return String.valueOf(value);
        throw cannotConvert("String");
    }

    private Datetime asDatetime() {
        if (datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.TIME
                || datatype == Schema.Datatype.DATETIME) {
            return new Datetime((Datetime) value);
        }
        throw cannotConvert("Datetime");
    }

    private Name asName() {
        if (datatype == Schema.Datatype.ENUMERATION) return Name.getName((String) value);
        throw new InvalidConversionException("The field is not an Enumeration Constant");
    }

    private InvalidConversionException cannotConvert(String target) {
        return new InvalidConversionException("Cannot convert " + datatype + " to " + target);
    }

    // ---- writing, as a request is written -------------------------------------------------------------------------

    @Override
    public void setElement(Name name, boolean value) {
        setElement(name.toString(), value);
    }

    @Override
    public void setElement(String name, boolean value) {
        put(bool(name, value));
    }

    @Override
    public void setElement(Name name, char value) {
        setElement(name.toString(), value);
    }

    @Override
    public void setElement(String name, char value) {
        put(character(name, value));
    }

    @Override
    public void setElement(Name name, int value) {
        setElement(name.toString(), value);
    }

    @Override
    public void setElement(String name, int value) {
        put(int32(name, value));
    }

    @Override
    public void setElement(Name name, long value) {
        setElement(name.toString(), value);
    }

    @Override
    public void setElement(String name, long value) {
        put(int64(name, value));
    }

    @Override
    public void setElement(Name name, double value) {
        setElement(name.toString(), value);
    }

    @Override
    public void setElement(String name, double value) {
        put(float64(name, value));
    }

    @Override
    public void setElement(Name name, float value) {
        setElement(name.toString(), value);
    }

    @Override
    public void setElement(String name, float value) {
        put(float32(name, value));
    }

    @Override
    public void setElement(Name name, Datetime value) {
        setElement(name.toString(), value);
    }

    /**
     * Without a schema to say what the element is, the parts the {@code Datetime} has decide between DATETIME, DATE
     * and TIME.
     */
    @Override
    public void setElement(String name, Datetime value) {
        boolean hasDate = value.hasParts(Datetime.DATE);
        boolean hasTime = value.hasParts(Datetime.TIME);
        put(hasDate && hasTime ? datetime(name, value) : hasDate ? date(name, value) : time(name, value));
    }

    @Override
    public void setElement(Name name, String value) {
        setElement(name.toString(), value);
    }

    @Override
    public void setElement(String name, String value) {
        put(string(name, value));
    }

    @Override
    public void appendValue(String value) {
        add(string(name.toString(), value));
    }

    @Override
    public Element appendElement() {
        RecordedElement element = sequence(name.toString());
        add(element);
        return element;
    }

    // ---- printing, as the real element prints ---------------------------------------------------------------------

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder();
        print(out, 0);
        return out.toString();
    }

    private void print(StringBuilder out, int depth) {
        String indent = INDENT.repeat(depth);
        switch (kind) {
            case SCALAR -> out.append(indent).append(name).append(" = ").append(printedValue()).append('\n');
            case SEQUENCE -> {
                out.append(indent).append(name).append(" = {\n");
                for (RecordedElement child : children.values()) child.print(out, depth + 1);
                out.append(indent).append("}\n");
            }
            case ARRAY -> {
                out.append(indent).append(name).append("[] = {\n");
                if (datatype == Schema.Datatype.SEQUENCE) {
                    for (RecordedElement value : values) value.print(out, depth + 1);
                } else if (!values.isEmpty()) {
                    out.append(indent).append(INDENT)
                            .append(values.stream().map(RecordedElement::asString).collect(Collectors.joining(", ")))
                            .append('\n');
                }
                out.append(indent).append("}\n");
            }
        }
    }

    private String printedValue() {
        if (value == null) return "";
        if (datatype == Schema.Datatype.STRING) return '"' + asString() + '"';
        if (datatype == Schema.Datatype.CHAR) return "'" + asString() + "'";
        return asString();
    }

    // ---- everything the library does not read ---------------------------------------------------------------------

    private UnsupportedOperationException unsupported(String method) {
        return new UnsupportedOperationException("RecordedElement does not implement " + method + "; element: " + name);
    }

    @Override public boolean isComplexType() { throw unsupported("isComplexType()"); }
    @Override public boolean isReadOnly() { throw unsupported("isReadOnly()"); }
    @Override public SchemaElementDefinition elementDefinition() { throw unsupported("elementDefinition()"); }
    @Override public SchemaTypeDefinition typeDefinition() { throw unsupported("typeDefinition()"); }
    @Deprecated @Override public boolean valueIsNull(int index) { throw unsupported("valueIsNull(int)"); }
    @Override public boolean isNullValue(int index) { throw unsupported("isNullValue(int)"); }
    @Override public boolean isEqualTo(Constant constant) { throw unsupported("isEqualTo(Constant)"); }
    @Override public boolean isEqualTo(Constant constant, int index) { throw unsupported("isEqualTo(Constant, int)"); }
    @Override public Constant findConstant(ConstantsList constants) { throw unsupported("findConstant(ConstantsList)"); }
    @Override public Constant findConstant(ConstantsList constants, int index) { throw unsupported("findConstant(ConstantsList, int)"); }
    @Override public byte[] getValueAsBytes() { throw unsupported("getValueAsBytes()"); }
    @Override public byte[] getValueAsBytes(int index) { throw unsupported("getValueAsBytes(int)"); }
    @Override public Datetime getValueAsDate() { throw unsupported("getValueAsDate()"); }
    @Override public Datetime getValueAsDate(int index) { throw unsupported("getValueAsDate(int)"); }
    @Override public Datetime getValueAsTime() { throw unsupported("getValueAsTime()"); }
    @Override public Datetime getValueAsTime(int index) { throw unsupported("getValueAsTime(int)"); }
    @Override public Constant getValueAsEnumeration() { throw unsupported("getValueAsEnumeration()"); }
    @Override public Constant getValueAsEnumeration(int index) { throw unsupported("getValueAsEnumeration(int)"); }
    @Override public boolean getElementAsBool(Name name) { throw unsupported("getElementAsBool(Name)"); }
    @Override public boolean getElementAsBool(String name) { throw unsupported("getElementAsBool(String)"); }
    @Override public char getElementAsChar(Name name) { throw unsupported("getElementAsChar(Name)"); }
    @Override public char getElementAsChar(String name) { throw unsupported("getElementAsChar(String)"); }
    @Override public long getElementAsInt64(Name name) { throw unsupported("getElementAsInt64(Name)"); }
    @Override public long getElementAsInt64(String name) { throw unsupported("getElementAsInt64(String)"); }
    @Override public double getElementAsFloat64(Name name) { throw unsupported("getElementAsFloat64(Name)"); }
    @Override public double getElementAsFloat64(String name) { throw unsupported("getElementAsFloat64(String)"); }
    @Override public float getElementAsFloat32(Name name) { throw unsupported("getElementAsFloat32(Name)"); }
    @Override public float getElementAsFloat32(String name) { throw unsupported("getElementAsFloat32(String)"); }
    @Override public byte[] getElementAsBytes(Name name) { throw unsupported("getElementAsBytes(Name)"); }
    @Override public byte[] getElementAsBytes(String name) { throw unsupported("getElementAsBytes(String)"); }
    @Override public Datetime getElementAsDatetime(Name name) { throw unsupported("getElementAsDatetime(Name)"); }
    @Override public Datetime getElementAsDatetime(String name) { throw unsupported("getElementAsDatetime(String)"); }
    @Override public Datetime getElementAsDate(Name name) { throw unsupported("getElementAsDate(Name)"); }
    @Override public Datetime getElementAsDate(String name) { throw unsupported("getElementAsDate(String)"); }
    @Override public Datetime getElementAsTime(Name name) { throw unsupported("getElementAsTime(Name)"); }
    @Override public Datetime getElementAsTime(String name) { throw unsupported("getElementAsTime(String)"); }
    @Override public Name getElementAsName(Name name) { throw unsupported("getElementAsName(Name)"); }
    @Override public Name getElementAsName(String name) { throw unsupported("getElementAsName(String)"); }
    @Override public Element getChoice() { throw unsupported("getChoice()"); }
    @Override public void print(OutputStream stream) { throw unsupported("print(OutputStream)"); }
    @Override public void print(Writer writer) { throw unsupported("print(Writer)"); }
    @Override public Object clone() { throw unsupported("clone()"); }
    @Override public void appendValue(boolean value) { throw unsupported("appendValue(boolean)"); }
    @Override public void appendValue(char value) { throw unsupported("appendValue(char)"); }
    @Override public void appendValue(int value) { throw unsupported("appendValue(int)"); }
    @Override public void appendValue(long value) { throw unsupported("appendValue(long)"); }
    @Override public void appendValue(double value) { throw unsupported("appendValue(double)"); }
    @Override public void appendValue(float value) { throw unsupported("appendValue(float)"); }
    @Override public void appendValue(Datetime value) { throw unsupported("appendValue(Datetime)"); }
    @Override public void appendValue(Constant value) { throw unsupported("appendValue(Constant)"); }
    @Override public void appendValue(Name value) { throw unsupported("appendValue(Name)"); }
    @Override public void appendValue(byte[] value) { throw unsupported("appendValue(byte[])"); }
    @Override public void setElement(Name name, Constant value) { throw unsupported("setElement(Name, Constant)"); }
    @Override public void setElement(String name, Constant value) { throw unsupported("setElement(String, Constant)"); }
    @Override public void setElement(Name name, Name value) { throw unsupported("setElement(Name, Name)"); }
    @Override public void setElement(String name, Name value) { throw unsupported("setElement(String, Name)"); }
    @Override public void setElement(Name name, byte[] value) { throw unsupported("setElement(Name, byte[])"); }
    @Override public void setElement(String name, byte[] value) { throw unsupported("setElement(String, byte[])"); }
    @Override public Element setChoice(Name name) { throw unsupported("setChoice(Name)"); }
    @Override public Element setChoice(String name) { throw unsupported("setChoice(String)"); }
    @Override public void setValue(boolean value) { throw unsupported("setValue(boolean)"); }
    @Override public void setValue(boolean value, int index) { throw unsupported("setValue(boolean, int)"); }
    @Override public void setValue(char value) { throw unsupported("setValue(char)"); }
    @Override public void setValue(char value, int index) { throw unsupported("setValue(char, int)"); }
    @Override public void setValue(int value) { throw unsupported("setValue(int)"); }
    @Override public void setValue(int value, int index) { throw unsupported("setValue(int, int)"); }
    @Override public void setValue(long value) { throw unsupported("setValue(long)"); }
    @Override public void setValue(long value, int index) { throw unsupported("setValue(long, int)"); }
    @Override public void setValue(double value) { throw unsupported("setValue(double)"); }
    @Override public void setValue(double value, int index) { throw unsupported("setValue(double, int)"); }
    @Override public void setValue(float value) { throw unsupported("setValue(float)"); }
    @Override public void setValue(float value, int index) { throw unsupported("setValue(float, int)"); }
    @Override public void setValue(Datetime value) { throw unsupported("setValue(Datetime)"); }
    @Override public void setValue(Datetime value, int index) { throw unsupported("setValue(Datetime, int)"); }
    @Override public void setValue(Constant value) { throw unsupported("setValue(Constant)"); }
    @Override public void setValue(Constant value, int index) { throw unsupported("setValue(Constant, int)"); }
    @Override public void setValue(Name value) { throw unsupported("setValue(Name)"); }
    @Override public void setValue(Name value, int index) { throw unsupported("setValue(Name, int)"); }
    @Override public void setValue(String value) { throw unsupported("setValue(String)"); }
    @Override public void setValue(String value, int index) { throw unsupported("setValue(String, int)"); }
    @Override public void setValue(byte[] value) { throw unsupported("setValue(byte[])"); }
    @Override public void setValue(byte[] value, int index) { throw unsupported("setValue(byte[], int)"); }
}
