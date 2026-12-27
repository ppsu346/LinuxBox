package com.linuxbox.app.runtime;

/** 1.34.0（RT-001 / RT-006）：某一时刻运行时状态的只读快照 */
public final class RuntimeStatus {

    public final RuntimeState state;
    public final String backend;
    public final String flavorId;
    public final String geometry;
    public final boolean portOpen;
    public final String sessionId;
    public final String message;
    public final String phase;

    public RuntimeStatus(RuntimeState state, String backend, String flavorId, String geometry,
                         boolean portOpen, String sessionId, String phase, String message) {
        this.state = state;
        this.backend = backend;
        this.flavorId = flavorId == null ? "" : flavorId;
        this.geometry = geometry == null ? "" : geometry;
        this.portOpen = portOpen;
        this.sessionId = sessionId == null ? "-" : sessionId;
        this.phase = phase == null ? "" : phase;
        this.message = message == null ? "" : message;
    }

    public String toText() {
        return "state=" + state + "(" + state.label() + ") backend=" + backend
                + " flavor=" + flavorId + " geom=" + geometry
                + " port5901=" + (portOpen ? "OPEN" : "CLOSED")
                + " session=" + sessionId + " phase=" + phase
                + (message.isEmpty() ? "" : " msg=" + message);
    }

    @Override
    public String toString() {
        return toText();
    }
}
