package consumer;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.testing.FakeBloombergSession;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FakeSessionTest {

    @Test
    void answersWhatItIsScriptedWith() {
        Field<Double> pxLast = Field.of("PX_LAST", Double.class);
        try (BloombergSession session = new FakeBloombergSession().reference("IBM US Equity", pxLast, 123.5)) {
            assertEquals(123.5, session.get("IBM US Equity", pxLast));
        }
    }
}
