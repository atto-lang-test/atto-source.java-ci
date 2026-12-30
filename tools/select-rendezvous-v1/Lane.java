import java.util.*;
import java.util.function.ToLongFunction;

// ENTRY_POINT
// Experimental single-owner execution. Only await can observe completion.
// There are no external producers or positive-duration timers in this profile.
class Lane {
    static class GuestError extends RuntimeException {
        GuestError(String code) { super(code); }
    }

    static class Channel {
        final int capacity;
        final ArrayDeque<Long> queue = new ArrayDeque<>();
        Channel(int capacity) { this.capacity = capacity; }
    }

    record Part(int ordinal, long value) {}
    record Hit(long version, long key, List<Part> parts, ToLongFunction<Hit> project) {
        long value() {
            if (project != null) return project.applyAsLong(this);
            if (parts.size() != 1 || parts.getFirst().ordinal != -1)
                throw new GuestError("E_SELECTION_NO_VALUE");
            return parts.getFirst().value;
        }
        Part part(int i) {
            if (i >= parts.size() || parts.getFirst().ordinal < 0)
                throw new GuestError("E_SELECTION_MISSING_PART");
            return parts.get(i);
        }
        long member(int index) {
            return parts.stream().filter(p -> p.ordinal == index).findFirst().orElseThrow().value;
        }
    }

    record Arm(long key, Channel send, long payload, int take,
               List<Channel> inputs, ToLongFunction<Hit> project) {}
    static Arm send(long key, Channel ch, long payload) {
        return new Arm(key, ch, payload, 0, List.of(), null);
    }
    static Arm read(long key, int take, ToLongFunction<Hit> project, Channel... inputs) {
        return new Arm(key, null, 0, take, List.of(inputs), project);
    }
    static class Plan extends LinkedHashMap<Long, Arm> {
        long version;
        final Set<Long> disabled = new HashSet<>();
        void drop(long key) { remove(key); disabled.remove(key); }
        void reset() { clear(); disabled.clear(); }
        void add(Arm arm) { disabled.remove(arm.key); put(arm.key, arm); }
    }

    static class Ticket {
        final Plan plan;
        Hit result;
        boolean cancelled;
        Ticket(Plan plan) { this.plan = plan; }
        Hit join() {
            if (cancelled) throw new GuestError("E_SELECT_CANCELLED");
            if (result == null) throw new GuestError("E_LIVE_SELECT_NO_PRODUCER");
            return result;
        }
    }

    final List<Ticket> pending = new ArrayList<>();

    Ticket start(Plan plan, boolean live) {
        Plan view = new Plan();
        if (!live) { view.putAll(plan); view.disabled.addAll(plan.disabled); view.version = plan.version; }
        Ticket ticket = new Ticket(live ? plan : view);
        pending.add(ticket);
        pump();
        return ticket;
    }

    void cancel(Ticket ticket) {
        if (pending.remove(ticket)) ticket.cancelled = true;
    }

    void write(Channel ch, long value) {
        if (ch.capacity > 0) {
            if (ch.queue.size() >= ch.capacity) throw new GuestError("E_LIVE_WRITE_WOULD_BLOCK");
            ch.queue.add(value);
            pump();
            return;
        }
        Plan plan = new Plan();
        plan.add(send(0, ch, value));
        Ticket writer = start(plan, false);
        if (pending.remove(writer)) throw new GuestError("E_LIVE_WRITE_WOULD_BLOCK");
    }

    record Edge(Ticket owner, Arm arm) {}

    // Find an augmenting path without consuming a message. A ticket offering
    // several sends may occupy at most one position in the final assignment.
    boolean assign(Ticket reader, Arm group, int index, Map<Ticket,Integer> used,
                   Edge[] edges, Set<Ticket> visited) {
        Channel input = group.inputs.get(index);
        for (Ticket writer : pending) {
            if (writer == reader || visited.contains(writer)) continue;
            for (Arm offer : writer.plan.values()) {
                if (offer.send != input || writer.plan.disabled.contains(offer.key)) continue;
                visited.add(writer);
                Integer old = used.get(writer);
                if (old == null || assign(reader, group, old, used, edges, visited)) {
                    used.put(writer, index);
                    edges[index] = new Edge(writer, offer);
                    return true;
                }
                break;
            }
        }
        return false;
    }

    boolean commit(Ticket reader, Arm group) {
        if (group.send != null) {
            if (group.send.queue.size() >= group.send.capacity) return false;
            group.send.queue.add(group.payload);
            reader.result = new Hit(reader.plan.version, group.key, List.of(), null);
            return true;
        }
        var used = new HashMap<Ticket,Integer>();
        var edges = new Edge[group.inputs.size()];
        var chosen = new ArrayList<Integer>();
        for (int i = 0; i < edges.length && chosen.size() < group.take; i++) {
            Channel ch = group.inputs.get(i);
            if (ch.capacity == 0 ? assign(reader, group, i, used, edges, new HashSet<>())
                                 : !ch.queue.isEmpty()) chosen.add(i);
        }
        if (chosen.size() != group.take) return false;

        var parts = new ArrayList<Part>();
        for (int i : chosen) {
            Edge edge = edges[i];
            if (edge == null) {
                parts.add(new Part(i, group.inputs.get(i).queue.remove()));
            } else {
                parts.add(new Part(i, edge.arm.payload));
                edge.owner.result = new Hit(edge.owner.plan.version, edge.arm.key, List.of(), null);
            }
        }
        if (group.inputs.size() == 1 && group.project == null)
            parts.set(0, new Part(-1, parts.getFirst().value));
        reader.result = new Hit(reader.plan.version, group.key, parts, group.project);
        return true;
    }

    void pump() {
        // A successful turn retires at least one ticket. Restart in registration
        // order so newly freed buffer capacity can wake an earlier sender.
        while (true) {
            boolean progressed = false;
            outer: for (Ticket t : pending) {
                for (Arm arm : t.plan.values()) {
                    if (!t.plan.disabled.contains(arm.key) && commit(t, arm)) {
                        progressed = true;
                        break outer;
                    }
                }
            }
            if (!progressed) return;
            pending.removeIf(t -> t.result != null);
        }
    }
}
