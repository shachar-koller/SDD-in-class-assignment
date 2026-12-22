package dynamo.node;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Recent events, kept in memory for the console. Notable events are also printed. Client requests are
 * kept in a separate list so that a busy cluster does not push out the interesting events.
 */
public final class EventLog {
    private static final int LIMIT = 500;

    public record Event(String time, String nodeId, String level, String requestId, String message) {}

    private final String nodeId;
    private final boolean print;
    private final Deque<Event> events = new ArrayDeque<>();
    private final Deque<Event> requests = new ArrayDeque<>();

    public EventLog(String nodeId, boolean print) {
        this.nodeId = nodeId;
        this.print = print;
    }

    public void info(String message) {
        notable("INFO", message);
    }

    public void warn(String message) {
        notable("WARN", message);
    }

    public void request(String requestId, String message) {
        add(requests, new Event(Instant.now().toString(), nodeId, "INFO", requestId, message));
    }

    private void notable(String level, String message) {
        Event event = new Event(Instant.now().toString(), nodeId, level, null, message);
        add(events, event);
        if (print) System.out.println(event.time() + " " + nodeId + " " + level + " " + message);
    }

    private static void add(Deque<Event> list, Event event) {
        synchronized (list) {
            list.addLast(event);
            if (list.size() > LIMIT) list.removeFirst();
        }
    }

    public List<Event> events() {
        return copy(events);
    }

    public List<Event> requests() {
        return copy(requests);
    }

    private static List<Event> copy(Deque<Event> list) {
        synchronized (list) {
            return new ArrayList<>(list);
        }
    }
}
