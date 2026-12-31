package il.ac.bgu.cs.bp.bpjs.context;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ContextImageTest {

    private static TableImage table(String name, long... ids) {
        List<Object[]> rows = new ArrayList<>();
        for (long id : ids) {
            rows.add(new Object[]{id});
        }
        return new TableImage(name, List.of("id"), rows);
    }

    private static Object roundTrip(Object value) throws IOException, ClassNotFoundException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return in.readObject();
        }
    }

    @Test
    void imagesAreValues() throws Exception {
        TableImage a1 = table("a", 1);
        TableImage a2 = table("a", 1);
        TableImage b = table("b");
        assertEquals(a1, a2);
        assertEquals(a1.hashCode(), a2.hashCode());
        ContextImage i1 = new ContextImage(List.of(a1, b));
        ContextImage i2 = i1.with(List.of(table("a", 2)));
        assertEquals(Set.of("a"), i2.tablesDifferingFrom(i1));
        assertSame(b, i2.tables().get("b"));
        assertNotEquals(i1, i2);
        assertEquals(i1, new ContextImage(List.of(a2, b)));
        assertEquals(i1.hashCode(), new ContextImage(List.of(a2, b)).hashCode());
        // survives Java serialization by value
        assertEquals(i2, roundTrip(i2));
        assertEquals(i2.hashCode(), roundTrip(i2).hashCode());
    }

    @Test
    void tablesAreKeyedByLowerCaseName() {
        ContextImage image = new ContextImage(List.of(table("Piece", 1)));
        assertEquals(Set.of("piece"), image.tables().keySet());
        assertEquals("Piece", image.tables().get("piece").name());
    }

    @Test
    void imagesCannotBeChanged() {
        Object[] row = {1L};
        TableImage a = new TableImage("a", List.of("id"), Collections.singletonList(row));
        row[0] = 2L;
        assertEquals(table("a", 1), a);
        assertThrows(UnsupportedOperationException.class, () -> a.rows().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.columns().clear());
        ContextImage image = new ContextImage(List.of(a));
        assertThrows(UnsupportedOperationException.class, () -> image.tables().clear());
    }
}
