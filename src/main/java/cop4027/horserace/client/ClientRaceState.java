package cop4027.horserace.client;

import cop4027.horserace.shared.Protocol.Snapshot;

/** One instance per connection, confined to the JavaFX application thread by the display. */
public final class ClientRaceState {
    private Snapshot latest;

    /** Call inside the queued UI update, before applying any snapshot to controls. */
    public boolean accept(Snapshot incoming) {
        if (!incoming.isNewerThan(latest)) {
            return false;
        }
        latest = incoming;
        return true;
    }

    public Snapshot latest() {
        return latest;
    }
}
