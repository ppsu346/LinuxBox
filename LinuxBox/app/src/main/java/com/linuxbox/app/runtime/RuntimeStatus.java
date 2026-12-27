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
    /** 1.35.0（RT-004）：最近一次三层实测快照 */
    public final RuntimeLayers layers;

    public RuntimeStatus(RuntimeState state, String backend, String flavorId, String geometry,
                         boolean portOpen, String sessionId, String phase, String message) {
        this(state, backend, flavorId, geometry, portOpen, sessionId, phase, message,
                RuntimeLayers.unknown());
    }

    /** 1.35.0（RT-004）：带三层实测结论的完整快照 */
    public RuntimeStatus(RuntimeState state, String backend, String flavorId, String geometry,
                         boolean portOpen, String sessionId, String phase, String message,
                         RuntimeLayers layers) {
        this.state = state;
        this.backend = backend;
        this.flavorId = flavorId == null ? "" : flavorId;
        this.geometry = geometry == null ? "" : geometry;
        this.portOpen = portOpen;
        this.sessionId = sessionId == null ? "-" : sessionId;
        this.phase = phase == null ? "" : phase;
        this.message = message == null ? "" : message;
        this.layers = layers == null ? RuntimeLayers.unknown() : layers;
    }

    public String toText() {
        return "state=" + state + "(" + state.label() + ") backend=" + backend
                + " flavor=" + flavorId + " geom=" + geometry
                + " port5901=" + (portOpen ? "OPEN" : "CLOSED")
                + " session=" + sessionId + " phase=" + phase
                + " layers=[" + layers.summary() + "]"
                + (message.isEmpty() ? "" : " msg=" + message);
    }

    @Override
    public String toString() {
        return toText();
    }
}
