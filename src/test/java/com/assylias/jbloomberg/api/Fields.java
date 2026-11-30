package com.assylias.jbloomberg.api;

import java.time.LocalDate;
import java.util.List;

/**
 * Shared {@link Field} handles and bulk row records used by the unit test suite.
 */
public final class Fields {

    public static final Field<Double> PX_LAST = Field.of("PX_LAST", Double.class);
    public static final Field<Double> PX_OPEN = Field.of("PX_OPEN", Double.class);
    public static final Field<Double> PX_HIGH = Field.of("PX_HIGH", Double.class);
    public static final Field<Double> PX_LOW = Field.of("PX_LOW", Double.class);
    public static final Field<Long> PX_VOLUME = Field.of("PX_VOLUME", Long.class);

    public static final Field<Double> BID = Field.of("BID", Double.class);
    public static final Field<Double> ASK = Field.of("ASK", Double.class);
    public static final Field<Double> LAST_PRICE = Field.of("LAST_PRICE", Double.class);
    public static final Field<Integer> BID_SIZE = Field.of("BID_SIZE", Integer.class);
    public static final Field<Integer> ASK_SIZE = Field.of("ASK_SIZE", Integer.class);
    public static final Field<Double> DELTA_MID_RT = Field.of("DELTA_MID_RT", Double.class);

    public static final Field<String> NAME = Field.of("NAME", String.class);
    public static final Field<Ccy> CRNCY = Field.of("CRNCY", Ccy.class);
    public static final Field<String> QUOTED_CRNCY = Field.of("QUOTED_CRNCY", String.class);
    public static final Field<Double> EQY_SH_OUT = Field.of("EQY_SH_OUT", Double.class);
    public static final Field<LocalDate> OPT_EXPIRE_DT = Field.of("OPT_EXPIRE_DT", LocalDate.class);
    public static final Field<Double> OPT_STRIKE_PX = Field.of("OPT_STRIKE_PX", Double.class);
    public static final Field<Double> BEST_EPS = Field.of("BEST_EPS", Double.class);
    public static final Field<Double> CRNCY_ADJ_PX_LAST = Field.of("CRNCY_ADJ_PX_LAST", Double.class);

    public static final Field<List<Dividend>> DVD_HIST = Field.bulk("DVD_HIST", Dividend.class);
    public static final Field<List<IndexMember>> INDX_MWEIGHT_HIST = Field.bulk("INDX_MWEIGHT_HIST", IndexMember.class);

    public record Dividend(LocalDate declaredDate, LocalDate exDate, LocalDate recordDate, LocalDate payableDate,
                           double dividendAmount, String dividendFrequency, String dividendType) {}

    public record IndexMember(@Field.Name("Index Member") String indexMember,
                              @Field.Name("Percent Weight") double percentWeight) {}

    private Fields() {}
}
