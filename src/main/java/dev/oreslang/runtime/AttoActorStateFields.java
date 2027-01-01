package dev.oreslang.runtime;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * The ordinary fields of one source actor. Numbers, bools and text live in its
 * own 32-bit native heap (atto-spec chapter 27 section 1), not in a Java map.
 * A field that holds an object keeps a Java reference, and does not move its
 * neighbours out of the heap.
 *
 * <p>Layout: a bitmap of initialized heap fields, one bit each in as many
 * little-endian 8-byte words as needed, then one word per heap field in
 * declaration order, as on the LLVM and .NET backends. A text field's word is
 * its length and its characters have their own region; {@link
 * AttoSealedStateCells} describes both. All of it is charged to the actor's heap
 * budget, readable only during its own turn, freed by {@link #close()} after an
 * upgrade, and otherwise freed with the actor.</p>
 *
 * <p>The key set is fixed. Values are {@code Long} for int, {@code Boolean} for
 * bool, {@code Double} for float, {@code String} for text, or the caller's
 * "uninitialized" sentinel; a heap field refuses anything else.</p>
 */
public final class AttoActorStateFields extends AbstractMap<String, Object> implements AutoCloseable {
    /** Only a bound for the length arithmetic. The actor's heap budget refuses far earlier. */
    private static final int MAX_TEXT_CHARS = 1 << 28;

    /** OBJECT is any type this layout cannot hold. */
    public enum Kind { INT, BOOL, FLOAT, TEXT, OBJECT }

    private final String[] names;
    private final Kind[] kinds;
    private final Object uninitialized;
    /** Position among the heap fields, or -1 for an OBJECT field. */
    private final int[] heapIndex;
    private final int bitmapWords;
    private final AttoSealedStateCells cells;
    /** Values of the OBJECT fields, by field index. */
    private final Object[] objects;

    private AttoActorStateFields(ActorNativeArena heap, String[] names, Kind[] kinds, Object uninitialized) {
        this.names = names;
        this.kinds = kinds;
        this.uninitialized = uninitialized;
        heapIndex = new int[names.length];
        objects = new Object[names.length];
        int heapFields = 0;
        for (int i = 0; i < names.length; i++) {
            heapIndex[i] = kinds[i] == Kind.OBJECT ? -1 : heapFields++;
            objects[i] = uninitialized;
        }
        bitmapWords = (heapFields + Long.SIZE - 1) / Long.SIZE;
        Object[] zeros = new Object[bitmapWords + heapFields];
        java.util.Arrays.fill(zeros, 0L);
        cells = new AttoSealedStateCells(heap, zeros, MAX_TEXT_CHARS);
    }

    /**
     * Storage for a new actor state, every field uninitialized. An actor with
     * only OBJECT fields keeps a Java map, as does a host without the native
     * library or without an actor heap. A heap budget refusal is not a
     * fallback: it throws.
     */
    public static Map<String, Object> create(
            ActorRuntime.ActorContext<?> context, List<String> names, List<Kind> kinds, Object uninitialized) {
        Objects.requireNonNull(uninitialized, "uninitialized");
        if (names.size() != kinds.size()) throw new IllegalArgumentException("field names and kinds differ");
        if (kinds.stream().anyMatch(kind -> kind != Kind.OBJECT)) {
            try {
                return new AttoActorStateFields(
                        context.heap(), names.toArray(String[]::new), kinds.toArray(Kind[]::new), uninitialized);
            } catch (UnsupportedOperationException | UnsatisfiedLinkError unavailable) {
                // No actor heap in this host; the managed map below is equivalent.
            }
        }
        LinkedHashMap<String, Object> managed = new LinkedHashMap<>();
        for (String name : names) managed.put(name, uninitialized);
        return managed;
    }

    private int indexOf(Object key) {
        for (int i = 0; i < names.length; i++) if (names[i].equals(key)) return i;
        return -1;
    }

    private Object load(int index) {
        int slot = heapIndex[index];
        if (slot < 0) {
            if (cells.closed()) throw new IllegalStateException("actor state fields are closed");
            return objects[index];
        }
        if ((cells.readInt(slot / Long.SIZE) & (1L << slot)) == 0) return uninitialized;
        int cell = bitmapWords + slot;
        return switch (kinds[index]) {
            case INT -> cells.readInt(cell);
            case BOOL -> cells.readBool(cell);
            case FLOAT -> Double.longBitsToDouble(cells.readInt(cell));
            case TEXT -> cells.readText(cell);
            case OBJECT -> throw new AssertionError();
        };
    }

    @Override public int size() { return names.length; }
    @Override public boolean containsKey(Object key) { return indexOf(key) >= 0; }

    @Override public Object get(Object key) {
        int index = indexOf(key);
        return index < 0 ? null : load(index);
    }

    @Override public Object put(String key, Object value) {
        int index = indexOf(key);
        if (index < 0) throw new IllegalArgumentException("unknown actor state field " + key);
        Object previous = load(index);
        int slot = heapIndex[index];
        if (slot < 0) {
            objects[index] = value;
            return previous;
        }
        int cell = bitmapWords + slot;
        Kind kind = kinds[index];
        if (kind == Kind.INT && (value instanceof Long || value instanceof Integer)) {
            cells.writeInt(cell, ((Number) value).longValue());
        } else if (kind == Kind.BOOL && value instanceof Boolean flag) {
            cells.writeInt(cell, flag ? 1L : 0L);
        } else if (kind == Kind.FLOAT && value instanceof Double number) {
            cells.writeInt(cell, Double.doubleToRawLongBits(number));
        } else if (kind == Kind.TEXT && value instanceof String text) {
            cells.store(new int[] {cell}, new Object[] {text});
        } else {
            throw new IllegalStateException("actor state field " + key + " is " + kind
                    + " and cannot hold " + (value == null ? "null" : value.getClass().getName()));
        }
        cells.writeInt(slot / Long.SIZE, cells.readInt(slot / Long.SIZE) | (1L << slot));
        return previous;
    }

    @Override public Set<Entry<String, Object>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() { return names.length; }
            @Override public Iterator<Entry<String, Object>> iterator() {
                return new Iterator<>() {
                    private int next;
                    @Override public boolean hasNext() { return next < names.length; }
                    @Override public Entry<String, Object> next() {
                        if (next >= names.length) throw new NoSuchElementException();
                        int index = next++;
                        return new SimpleImmutableEntry<>(names[index], load(index));
                    }
                };
            }
        };
    }

    /** Frees the heap fields and refunds their charge. Idempotent; owning turn only. */
    @Override public void close() {
        cells.close();
        java.util.Arrays.fill(objects, null);
    }
}
