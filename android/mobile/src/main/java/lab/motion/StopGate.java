package lab.motion;

import java.io.IOException;
import java.util.function.BiConsumer;

/** Shared across Activity recreation. Only the owning exchange may settle its STOP. */
final class StopGate {
    private final BiConsumer<Boolean,String> persist;
    private String source;
    private boolean matching;
    private Object owner;
    private boolean locked;

    StopGate(boolean uncertain, String source, BiConsumer<Boolean,String> persist) {
        this.source=uncertain ? source : "";
        this.persist=persist;
        locked=uncertain;
    }

    synchronized boolean locked() { return locked; }
    synchronized boolean busy() { return owner!=null; }

    synchronized void begin(Object token, boolean probe) throws IOException {
        if (owner!=null || (locked && !probe)) throw new IOException("STOP_UNVERIFIED");
        owner=token;
        matching=false;
        persist.accept(true,source);
    }

    synchronized boolean bind(Object token,String kind) {
        if (token!=owner || kind.isEmpty()) return false;
        if (source.isEmpty()) source=kind;
        matching=source.equals(kind);
        persist.accept(true,source);
        return matching;
    }

    synchronized void finish(Object token, boolean verified) {
        if (owner!=token) return;
        owner=null;
        locked=!verified || !matching;
        if (!locked) source="";
        persist.accept(locked,source);
    }
}
