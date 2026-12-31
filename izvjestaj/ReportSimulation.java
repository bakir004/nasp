package ba.etf.nasp.ratelimit;

import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Produces the data behind the simulation figures in the report. Every decision comes from the
 * application classes, driven by a manual clock; nothing here reimplements the algorithms.
 * Random traces use fixed seeds, so repeated runs write identical files.
 */
public final class ReportSimulation {

    private static final long MS = 1_000_000L;
    private static final long SECOND = 1_000_000_000L;
    private static final int REPETITIONS = 20;
    private static final long HORIZON = 600 * SECOND;

    private static long comparedArrivals;

    /** Both limiters on one clock. The scheduler only records the wait; no timers run. */
    private static final class Pair implements AutoCloseable {
        final AtomicLong clock = new AtomicLong();
        final AtomicLong delay = new AtomicLong();
        final TokenBucketLimiter token;
        final LeakyBucketLimiter leaky;

        Pair(int capacity, int windowSeconds) {
            token = new TokenBucketLimiter(capacity, windowSeconds, clock::get);
            leaky = new LeakyBucketLimiter(capacity, windowSeconds,
                    (task, delayNanos) -> delay.set(delayNanos), clock::get);
        }

        /** Returns the leaky bucket's planned wait, or -1 if both limiters reject. */
        long arrive(String client, long at) {
            clock.set(at);
            delay.set(0);
            var a = token.tryAcquire(client);
            var b = leaky.tryAcquire(client);
            if (a.allowed() != b.allowed() || a.remaining() != b.remaining()) {
                throw new IllegalStateException("Limiters disagree at " + at + " ns: " + a + " / " + b);
            }
            comparedArrivals++;
            return b.allowed() ? delay.get() : -1;
        }

        @Override
        public void close() {
            leaky.close();
        }
    }

    private record Summary(double acceptedPercent, double meanWaitMs, double maxWaitMs) {}

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args.length > 0 ? args[0] : "izvjestaj/podaci");
        Files.createDirectories(out);
        overloadTrace(out);
        controllerLoad(out);
        offeredLoad(out);
        capacity(out);
        System.out.println("Compared arrivals with identical decisions: " + comparedArrivals);
    }

    /** The report's overload scenario: 20 arrivals 100 ms apart, C = 4, W = 1 s. */
    private static void overloadTrace(Path out) throws Exception {
        final int capacity = 4;
        final long interval = 250 * MS;
        try (var pair = new Pair(capacity, 1);
                var requests = writer(out.resolve("zahtjevi.csv"));
                var state = writer(out.resolve("stanje.csv"));
                var cumulative = writer(out.resolve("kumulativno.csv"))) {
            requests.println("request,arrival_ms,accepted,release_token_ms,release_leaky_ms,wait_ms,"
                    + "credit,backlog");
            state.println("time_ms,credit,backlog");
            cumulative.println("time_ms,arrived,token,leaky");

            List<Long> releases = new ArrayList<>();
            long[] arrivals = new long[20];
            boolean[] accepted = new boolean[20];
            int next = 0;
            // Sampling every 10 ms hits every arrival, refill and release of this trace exactly.
            for (long now = 0; now <= 2800 * MS; now += 10 * MS) {
                if (next > 0) {
                    printState(state, pair, now, capacity, interval);
                }
                if (next < 20 && now == next * 100 * MS) {
                    if (next == 0) {
                        state.println("0,4.000,0.000");
                    }
                    long wait = pair.arrive("A", now);
                    arrivals[next] = now;
                    accepted[next] = wait >= 0;
                    if (wait >= 0) {
                        releases.add(now + wait);
                        requests.printf("%d,%d,1,%d,%d,%d,nan,nan%n", next + 1, now / MS, now / MS,
                                (now + wait) / MS, wait / MS);
                    } else {
                        // A rejection leaves the state untouched, so this is what the request found.
                        requests.printf("%d,%d,0,nan,nan,nan,%.3f,%.3f%n", next + 1, now / MS,
                                credit(pair, now, capacity, interval), backlog(pair, now, interval));
                    }
                    next++;
                    printState(state, pair, now, capacity, interval);
                }
                int token = 0;
                for (int i = 0; i < next; i++) {
                    token += accepted[i] ? 1 : 0;
                }
                final long t = now;
                long leaky = releases.stream().filter(r -> r <= t).count();
                cumulative.printf("%d,%d,%d,%d%n", now / MS, next, token, leaky);
            }
        }
    }

    // Reads the timestamps the limiters actually store and applies the report's definitions.
    private static void printState(PrintWriter out, Pair pair, long now, int capacity, long interval)
            throws ReflectiveOperationException {
        out.printf(Locale.ROOT, "%d,%.3f,%.3f%n", now / MS,
                credit(pair, now, capacity, interval), backlog(pair, now, interval));
    }

    private static double credit(Pair pair, long now, int capacity, long interval)
            throws ReflectiveOperationException {
        long emptyAt = storedTimestamp(pair.token);
        return (now - Math.max(emptyAt, now - capacity * interval)) / (double) interval;
    }

    private static double backlog(Pair pair, long now, long interval)
            throws ReflectiveOperationException {
        return Math.max(0, storedTimestamp(pair.leaky) - now) / (double) interval;
    }

    @SuppressWarnings("unchecked")
    private static long storedTimestamp(RateLimiter limiter) throws ReflectiveOperationException {
        Field field = limiter.getClass().getDeclaredField("buckets");
        field.setAccessible(true);
        return ((Map<String, AtomicLong>) field.get(limiter)).get("A").get();
    }

    /** Five clients each send a burst of six at 0, 2 and 4 s; counts releases per 250 ms. */
    private static void controllerLoad(Path out) throws IOException {
        int[] token = new int[24];
        int[] leaky = new int[24];
        try (var pair = new Pair(4, 1)) {
            for (long burst = 0; burst <= 4 * SECOND; burst += 2 * SECOND) {
                for (int client = 1; client <= 5; client++) {
                    for (int i = 0; i < 6; i++) {
                        long wait = pair.arrive("K" + client, burst);
                        if (wait >= 0) {
                            token[(int) (burst / (250 * MS))]++;
                            leaky[(int) ((burst + wait) / (250 * MS))]++;
                        }
                    }
                }
            }
        }
        try (var csv = writer(out.resolve("kontroler.csv"))) {
            csv.println("time_ms,token,leaky");
            for (int i = 0; i < token.length; i++) {
                csv.printf("%d,%d,%d%n", i * 250, token[i], leaky[i]);
            }
        }
    }

    /** One client, C = 4, W = 1 s, offered load from 1 to 12 requests per second. */
    private static void offeredLoad(Path out) throws IOException {
        try (var csv = writer(out.resolve("opterecenje.csv"))) {
            csv.println("rate,limit_pct,regular_pct,poisson_pct,regular_wait_ms,poisson_wait_ms,"
                    + "regular_max_ms,poisson_max_ms");
            for (double rate = 1; rate <= 12; rate += 0.5) {
                Summary regular = run(4, 1, rate, false, 0);
                Summary poisson = averagePoisson(4, 1, rate);
                csv.printf(Locale.ROOT, "%.1f,%.2f,%.2f,%.2f,%.1f,%.1f,%.1f,%.1f%n", rate,
                        100 * Math.min(1, 4 / rate), regular.acceptedPercent(),
                        poisson.acceptedPercent(), regular.meanWaitMs(), poisson.meanWaitMs(),
                        regular.maxWaitMs(), poisson.maxWaitMs());
            }
        }
    }

    /** Poisson arrivals at 80% of a fixed 4 requests per second, for growing capacity. */
    private static void capacity(Path out) throws IOException {
        try (var csv = writer(out.resolve("kapacitet.csv"))) {
            csv.println("capacity,rejected_pct,mean_wait_ms,limit_wait_ms");
            for (int window = 1; window <= 6; window++) {
                int capacity = 4 * window;
                Summary s = averagePoisson(capacity, window, 3.2);
                csv.printf(Locale.ROOT, "%d,%.3f,%.1f,%d%n", capacity, 100 - s.acceptedPercent(),
                        s.meanWaitMs(), (capacity - 1) * 250);
            }
        }
    }

    private static Summary averagePoisson(int capacity, int window, double rate) {
        double accepted = 0;
        double mean = 0;
        double max = 0;
        for (int seed = 1; seed <= REPETITIONS; seed++) {
            Summary s = run(capacity, window, rate, true, seed);
            accepted += s.acceptedPercent() / REPETITIONS;
            mean += s.meanWaitMs() / REPETITIONS;
            max = Math.max(max, s.maxWaitMs());
        }
        return new Summary(accepted, mean, max);
    }

    private static Summary run(int capacity, int window, double rate, boolean poisson, long seed) {
        var random = new SplittableRandom(seed);
        long arrivals = 0;
        long accepted = 0;
        double totalWait = 0;
        long maxWait = 0;
        try (var pair = new Pair(capacity, window)) {
            double at = 0;
            while (at < HORIZON) {
                long wait = pair.arrive("A", (long) at);
                arrivals++;
                if (wait >= 0) {
                    accepted++;
                    totalWait += wait;
                    maxWait = Math.max(maxWait, wait);
                }
                at = poisson
                        ? at - Math.log(1 - random.nextDouble()) * SECOND / rate
                        : arrivals * (SECOND / rate);
            }
        }
        return new Summary(100.0 * accepted / arrivals, totalWait / accepted / MS, maxWait / (double) MS);
    }

    private static PrintWriter writer(Path path) throws IOException {
        // Fixed line endings keep the files identical on every platform.
        return new PrintWriter(Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            @Override
            public void println(String line) {
                write(line + "\n");
            }

            @Override
            public PrintWriter printf(String format, Object... values) {
                write(String.format(Locale.ROOT, format.replace("%n", "\n"), values));
                return this;
            }

            @Override
            public PrintWriter printf(Locale locale, String format, Object... values) {
                return printf(format, values);
            }
        };
    }
}
