package dev.pumpwatch.pipeline.features;

import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Flag.Observation;
import java.time.Instant;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serializer;

/**
 * Compact binary form of {@link Agg} for the pane and window stores and the internal repartition topics. Every tick
 * reads and rewrites its pane, and every closed pane rewrites up to 120 overlapping windows, so this format is the
 * feature stage's main cost: as JSON, parsing and printing the per-second price map took most of the CPU.
 *
 * <p>A value starts with {@link #VERSION}. Values written as JSON by earlier versions (they start with '{') still
 * read, so state stores and changelogs from before the switch carry on. Fields are written in record order; a new
 * {@link Agg} field needs a new version here, and {@code AggSerdeTest} fails until it is added. The duplicate
 * sample's priorities ride in an optional tail after the timing tail, so values without it still read.
 */
public final class AggSerde implements Serde<Agg> {
    /** Format marker; JSON values start with '{' (0x7B) instead. */
    static final byte VERSION = 1;
    /** Record components this version writes; {@code AggSerdeTest} compares it with {@link Agg}. */
    static final int FIELDS = 18;
    // V1 readers finish after bursts, so they can still read the prefix during a rolling upgrade.
    static final byte TIMING_VERSION = 2;
    /** Marks the optional tail with {@link Agg#prios()}; values without it read with none (the old sample). */
    static final byte PRIO_VERSION = 3;

    @Override
    public Serializer<Agg> serializer() {
        return (topic, a) -> a == null ? null : write(a);
    }

    @Override
    public Deserializer<Agg> deserializer() {
        return (topic, bytes) -> bytes == null ? null : read(bytes);
    }

    static byte[] write(Agg a) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + 24 * a.secs().size() + 12 * a.prints().size()
                + 8 * a.hashes().size() + 16 * a.authors().size());
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(VERSION);
            out.writeLong(a.mentions());
            out.writeInt(a.authors().size());
            for (String s : a.authors()) out.writeUTF(s);
            out.writeLong(a.newAccounts());
            out.writeInt(a.hashes().size());
            for (long h : a.hashes()) out.writeLong(h);
            out.writeLong(a.trades());
            out.writeLong(a.volume());
            out.writeLong(a.dollarMicros());
            out.writeInt(a.secs().size());
            for (Map.Entry<Long, Agg.Pt> e : a.secs().entrySet()) {
                out.writeLong(e.getKey());
                out.writeLong(e.getValue().ms());
                out.writeDouble(e.getValue().price());
            }
            out.writeLong(a.ms());
            out.writeInt(a.cats().size());
            for (Cat c : a.cats()) {
                out.writeLong(c.ms());
                writeNullable(out, c.kind());
                writeNullable(out, c.source());
                out.writeInt(c.items().size());
                for (String i : c.items()) out.writeUTF(i);
            }
            out.writeLong(a.scoredPosts());
            out.writeLong(a.promoPosts());
            out.writeLong(a.campaignMentions());
            out.writeInt(a.prints().size());
            for (Map.Entry<Long, Integer> e : a.prints().entrySet()) {
                out.writeLong(e.getKey());
                out.writeInt(e.getValue());
            }
            out.writeLong(a.bursts());
            out.writeByte(TIMING_VERSION);
            writeObservation(out, a.firstPost());
            writeObservation(out, a.firstTrade());
            for (Cat c : a.cats()) writeArrival(out, c.receivedAt());
            if (!a.prios().isEmpty()) {
                out.writeByte(PRIO_VERSION);
                out.writeInt(a.prios().size());
                for (long p : a.prios()) out.writeLong(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return buf.toByteArray();
    }

    static Agg read(byte[] bytes) {
        if (bytes.length > 0 && bytes[0] == '{') return Json.fromJson(new String(bytes, StandardCharsets.UTF_8), Agg.class);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            byte v = in.readByte();
            if (v != VERSION) throw new IllegalArgumentException("unknown Agg format " + v);
            long mentions = in.readLong();
            int n = in.readInt();
            Set<String> authors = new HashSet<>(Math.max(4, n * 2));
            for (int i = 0; i < n; i++) authors.add(in.readUTF());
            long newAccounts = in.readLong();
            n = in.readInt();
            List<Long> hashes = new ArrayList<>(n);
            for (int i = 0; i < n; i++) hashes.add(in.readLong());
            long trades = in.readLong(), volume = in.readLong(), dollarMicros = in.readLong();
            n = in.readInt();
            Map<Long, Agg.Pt> secs = new TreeMap<>();
            for (int i = 0; i < n; i++) secs.put(in.readLong(), new Agg.Pt(in.readLong(), in.readDouble()));
            long ms = in.readLong();
            n = in.readInt();
            List<Cat> cats = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                long cms = in.readLong();
                String kind = readNullable(in), source = readNullable(in);
                int k = in.readInt();
                List<String> items = new ArrayList<>(k);
                for (int j = 0; j < k; j++) items.add(in.readUTF());
                cats.add(new Cat(cms, kind, source, items));
            }
            long scored = in.readLong(), promo = in.readLong(), campaign = in.readLong();
            n = in.readInt();
            Map<Long, Integer> prints = n == 0 ? Map.of() : new TreeMap<>();
            for (int i = 0; i < n; i++) prints.put(in.readLong(), in.readInt());
            long bursts = in.readLong();
            Observation post = null, trade = null;
            List<Long> prios = List.of();
            if (in.available() > 0) {
                if (in.readByte() != TIMING_VERSION) throw new IllegalArgumentException("unknown Agg timing format");
                post = readObservation(in);
                trade = readObservation(in);
                for (int i = 0; i < cats.size(); i++) {
                    Cat c = cats.get(i);
                    cats.set(i, new Cat(c.ms(), c.kind(), c.source(), c.items(), readArrival(in)));
                }
                if (in.available() > 0) {
                    if (in.readByte() != PRIO_VERSION) throw new IllegalArgumentException("unknown Agg sample format");
                    n = in.readInt();
                    prios = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) prios.add(in.readLong());
                }
            }
            return new Agg(mentions, authors, newAccounts, hashes, trades, volume, dollarMicros, secs, ms, cats, scored,
                    promo, campaign, prints, bursts, post, trade, prios);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeArrival(DataOutputStream out, Instant time) throws IOException {
        out.writeBoolean(time != null);
        if (time != null) {
            out.writeLong(time.getEpochSecond());
            out.writeInt(time.getNano());
        }
    }

    private static Instant readArrival(DataInputStream in) throws IOException {
        return in.readBoolean() ? Instant.ofEpochSecond(in.readLong(), in.readInt()) : null;
    }

    private static void writeObservation(DataOutputStream out, Observation point) throws IOException {
        out.writeBoolean(point != null);
        if (point != null) {
            out.writeLong(point.at().toEpochMilli());
            writeArrival(out, point.receivedAt());
        }
    }

    private static Observation readObservation(DataInputStream in) throws IOException {
        return in.readBoolean() ? new Observation(Instant.ofEpochMilli(in.readLong()), readArrival(in)) : null;
    }

    private static void writeNullable(DataOutputStream out, String s) throws IOException {
        out.writeBoolean(s != null);
        if (s != null) out.writeUTF(s);
    }

    private static String readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }
}
