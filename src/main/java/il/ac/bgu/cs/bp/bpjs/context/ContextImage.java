package il.ac.bgu.cs.bp.bpjs.context;

import java.io.Serializable;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/** The immutable state of the context: an image of every table. */
final class ContextImage implements Serializable {

    private static final long serialVersionUID = 1L;

    private final TreeMap<String, TableImage> tables = new TreeMap<>();
    private transient int hash;
    /** The engine this image is registered with; not part of the image's value. */
    private transient ContextEngine engine;
    /** Query results by query name, derived from the tables; not part of the image's value. */
    private transient Map<String, QueryResult> results;

    ContextImage(Collection<TableImage> tables) {
        tables.forEach(this::put);
    }

    private ContextImage(SortedMap<String, TableImage> tables, Collection<TableImage> replaced) {
        this.tables.putAll(tables);
        replaced.forEach(this::put);
    }

    private void put(TableImage table) {
        tables.put(table.name().toLowerCase(Locale.ROOT), table);
    }

    /** Null until an engine adopts the image. */
    ContextEngine engine() {
        return engine;
    }

    void attach(ContextEngine engine) {
        this.engine = engine;
    }

    /** The engine's cache of query results; to be used only under the engine's lock. */
    Map<String, QueryResult> cachedResults() {
        if (results == null) {
            results = new HashMap<>();
        }
        return results;
    }

    /** By table name, in lower case. */
    SortedMap<String, TableImage> tables() {
        return Collections.unmodifiableSortedMap(tables);
    }

    /** A new image where the given tables replace those of the same name. */
    ContextImage with(Collection<TableImage> replaced) {
        return new ContextImage(tables, replaced);
    }

    /** Names of tables whose TableImage object differs (by identity) from other's. */
    Set<String> tablesDifferingFrom(ContextImage other) {
        Set<String> names = new LinkedHashSet<>(tables.keySet());
        names.addAll(other.tables.keySet());
        names.removeIf(name -> tables.get(name) == other.tables.get(name));
        return names;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof ContextImage && hashCode() == other.hashCode()
                && tables.equals(((ContextImage) other).tables);
    }

    @Override
    public int hashCode() {
        if (hash == 0) {
            hash = tables.hashCode();
        }
        return hash;
    }

    @Override
    public String toString() {
        return "ContextImage" + tables.values();
    }
}
