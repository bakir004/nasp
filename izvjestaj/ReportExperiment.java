package ba.etf.nasp.ratelimit;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Replays the synthetic traces used in the report against the application classes. */
public final class ReportExperiment {
    private record Arrival(String client, long millis) {}

    public static void main(String[] args) {
        System.out.println("scenario,algorithm,request,client,arrival_ms,decision,planned_wait_ms,retry_after_s,remaining");
        replay("simultaneous", repeat(6, 0));
        replay("steady", repeat(8, 250));
        replay("overload", repeat(20, 100));
        replay("recovery", List.of(
                new Arrival("A", 0), new Arrival("A", 0), new Arrival("A", 0),
                new Arrival("A", 0), new Arrival("A", 0), new Arrival("A", 249),
                new Arrival("A", 250), new Arrival("A", 1250)));
        replay("isolation", List.of(
                new Arrival("A", 0), new Arrival("A", 0), new Arrival("A", 0),
                new Arrival("A", 0), new Arrival("A", 0), new Arrival("B", 0),
                new Arrival("B", 0)));
    }

    private static List<Arrival> repeat(int count, int spacingMillis) {
        List<Arrival> arrivals = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            arrivals.add(new Arrival("A", (long) i * spacingMillis));
        }
        return arrivals;
    }

    private static void replay(String scenario, List<Arrival> arrivals) {
        AtomicLong clock = new AtomicLong();
        AtomicLong scheduledDelay = new AtomicLong();
        var token = new TokenBucketLimiter(4, 1, clock::get);
        try (var leaky = new LeakyBucketLimiter(4, 1,
                (task, delay) -> scheduledDelay.set(delay), clock::get)) {
            run(scenario, "token", arrivals, token, clock, scheduledDelay);
            run(scenario, "leaky", arrivals, leaky, clock, scheduledDelay);
        }
    }

    private static void run(String scenario, String algorithm, List<Arrival> arrivals,
            RateLimiter limiter, AtomicLong clock, AtomicLong scheduledDelay) {
        for (int i = 0; i < arrivals.size(); i++) {
            Arrival arrival = arrivals.get(i);
            clock.set(arrival.millis() * 1_000_000);
            scheduledDelay.set(0);
            var decision = limiter.tryAcquire(arrival.client());
            String outcome;
            String plannedWait;
            if (decision.allowed()) {
                outcome = decision.ready().isDone() ? "immediate" : "queued";
                plannedWait = Long.toString(scheduledDelay.get() / 1_000_000);
            } else {
                outcome = "rejected";
                plannedWait = "";
            }
            System.out.printf("%s,%s,%d,%s,%d,%s,%s,%d,%d%n",
                    scenario, algorithm, i + 1, arrival.client(), arrival.millis(),
                    outcome, plannedWait, decision.retryAfterSeconds(), decision.remaining());
        }
    }
}
