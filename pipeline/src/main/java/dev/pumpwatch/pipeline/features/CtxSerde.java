package dev.pumpwatch.pipeline.features;

import dev.pumpwatch.common.Json;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serializer;

/**
 * Compact binary form of {@link Ctx} for the "ctx" store. Every trade, mention and catalyst reads and rewrites its
 * ticker's context (up to about 170 hour buckets and a day of catalysts), so as JSON this was a large share of the
 * feature stage's per-record work, like the pane format before {@link AggSerde}.
 *
 * <p>A value starts with {@link #VERSION}. JSON values from earlier versions (they start with '{') still read, so the
 * store and its changelog carry on; the first write after the upgrade turns each one binary. A new {@link Ctx} field
 * needs a new version here, and {@code CtxSerdeTest} fails until it is added. Version 2 adds each bucket's
 * {@link Ctx.Bucket#volFromMin()}; version 1 values still read, with 0 (a full hour) for it.
 */
public final class CtxSerde implements Serde<Ctx> {
    static final byte VERSION = 2;
    /** Record components this version writes; {@code CtxSerdeTest} compares it with {@link Ctx}. */
    static final int FIELDS = 4;

    @Override
    public Serializer<Ctx> serializer() {
        return (topic, c) -> c == null ? null : write(c);
    }

    @Override
    public Deserializer<Ctx> deserializer() {
        return (topic, bytes) -> bytes == null ? null : read(bytes);
    }

    static byte[] write(Ctx c) {
        var buf = new ByteArrayOutputStream(32 + 24 * c.hours().size() + 64 * c.cats().size());
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(VERSION);
            out.writeLong(c.latestMs());
            out.writeLong(c.firstMs());
            out.writeInt(c.hours().size());
            for (Map.Entry<Long, Ctx.Bucket> e : c.hours().entrySet()) {
                out.writeLong(e.getKey());
                out.writeDouble(e.getValue().mentions());
                out.writeDouble(e.getValue().volume());
                out.writeByte(e.getValue().volFromMin());
            }
            out.writeInt(c.cats().size());
            for (Cat cat : c.cats()) {
                out.writeLong(cat.ms());
                writeNullable(out, cat.kind());
                writeNullable(out, cat.source());
                out.writeInt(cat.items().size());
                for (String item : cat.items()) out.writeUTF(item);
                out.writeBoolean(cat.receivedAt() != null);
                if (cat.receivedAt() != null) {
                    out.writeLong(cat.receivedAt().getEpochSecond());
                    out.writeInt(cat.receivedAt().getNano());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return buf.toByteArray();
    }

    static Ctx read(byte[] bytes) {
        if (bytes.length > 0 && bytes[0] == '{') return Json.fromJson(new String(bytes, StandardCharsets.UTF_8), Ctx.class);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            byte v = in.readByte();
            if (v != 1 && v != VERSION) throw new IllegalArgumentException("unknown Ctx format " + v);
            long latest = in.readLong();
            long first = in.readLong();
            int n = in.readInt();
            Map<Long, Ctx.Bucket> hours = new TreeMap<>();
            for (int i = 0; i < n; i++) {
                long hour = in.readLong();
                double mentions = in.readDouble(), volume = in.readDouble();
                hours.put(hour, new Ctx.Bucket(mentions, volume, v == 1 ? 0 : in.readByte()));
            }
            int m = in.readInt();
            List<Cat> cats = new ArrayList<>(m);
            for (int i = 0; i < m; i++) {
                long ms = in.readLong();
                String kind = readNullable(in), source = readNullable(in);
                int k = in.readInt();
                List<String> items = new ArrayList<>(k);
                for (int j = 0; j < k; j++) items.add(in.readUTF());
                Instant received = in.readBoolean() ? Instant.ofEpochSecond(in.readLong(), in.readInt()) : null;
                cats.add(new Cat(ms, kind, source, List.copyOf(items), received));
            }
            return new Ctx(hours, cats, latest, first);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeNullable(DataOutputStream out, String s) throws IOException {
        out.writeBoolean(s != null);
        if (s != null) out.writeUTF(s);
    }

    private static String readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }
}
