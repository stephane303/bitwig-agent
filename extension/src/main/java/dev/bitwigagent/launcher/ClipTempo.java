package dev.bitwigagent.launcher;

import com.bitwig.extension.controller.api.Transport;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.bitwigagent.arranger.ArrangerModule;
import dev.bitwigagent.core.Batch;
import dev.bitwigagent.core.Errors;
import dev.bitwigagent.core.HostOperation;
import dev.bitwigagent.core.Outcome;
import dev.bitwigagent.core.PortHandle;
import dev.bitwigagent.core.Reason;
import dev.bitwigagent.core.Results;
import dev.bitwigagent.core.Scheduler;
import dev.bitwigagent.core.Verification;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Bitwig's Set Event Tempo and Set Project Tempo on one audio clip, launcher or arranger, without the dialog, a
 * selection or keyboard focus. Set Event Tempo gives the clip's audio events a fixed tempo and reads each event's tempo
 * back natively; Set Project Tempo sets the project tempo to the clip's tempo and reads the transport tempo back.
 */
public final class ClipTempo {
    /** The native tempo writes; every method but {@link #execute} runs on the native document thread. */
    public interface Access extends AudioClipWrite.Executor {
        /**
         * Gives every audio event of {@code clip} the fixed tempo {@code tempo} (keeping its audio end, or its length
         * in beats) in one Undo step; the events' tempos and lengths before and after.
         */
        Stretched stretch(AudioClipWrite.Clip clip, double tempo, boolean keepEnd, Runnable check, Shape admit);

        Modes mode(AudioClipWrite.Clip clip, StretchMode mode, Runnable check, Predicate<List<String>> admit);

        /** Sets the project tempo to the clip's tempo when {@code admit} takes it; the clip's tempo. */
        double project(AudioClipWrite.Clip clip, Runnable check, Elevate admit);
    }

    /** Runs right before Set Event Tempo with the clip's audio events, null when it is not an audio clip. */
    @FunctionalInterface
    public interface Shape {
        void admit(Events events);
    }

    /** Runs right before the project tempo write with whether the clip is audio and its tempo; false writes nothing. */
    @FunctionalInterface
    public interface Elevate {
        boolean admit(boolean audio, double tempo);
    }

    public static final class Events {
        private final Double[] tempo, length;

        public Events(double[] tempo, double[] length, boolean[] linear) {
            this.tempo = new Double[tempo.length];
            this.length = new Double[tempo.length];
            for (int i = 0; i < tempo.length; i++) {
                this.tempo[i] = linear[i] && Double.isFinite(tempo[i]) ? tempo[i] : null;
                this.length[i] = Double.isFinite(length[i]) ? length[i] : null;
            }
        }
    }

    public static final class Stretched {
        private final Events before, after;

        public Stretched(Events before, Events after) {
            this.before = before;
            this.after = after;
        }

        private boolean matches(double tempo) {
            if (after.tempo.length != before.tempo.length) return false;
            for (int i = 0; i < after.tempo.length; i++) {
                Double observed = after.tempo[i];
                if (observed == null || after.length[i] == null || Math.abs(observed - tempo) > EPS) return false;
            }
            return true;
        }
    }

    static final String STRETCH = "clips.stretch", PROJECT = "clips.transform";
    /** Event tempos are float in Bitwig's model (140 read back as 139.999995, X12b probe). */
    static final double EPS = 0.01;
    /** The project tempo is a double: only an equal tempo is already matched. */
    static final double SAME_TEMPO = 1e-6;

    static final String AUTOMATION_NOTE = "Set Project Tempo temporarily overrides tempo automation, as in Bitwig.";

    private final Scheduler scheduler;
    private final AudioClipWrite writes;
    private final PortHandle<Access> port;
    private final Transport transport;

    public ClipTempo(LauncherState state, ArrangerModule arranger, PortHandle<Access> port, Transport transport) {
        this.scheduler = state.scheduler;
        writes = new AudioClipWrite(state, arranger);
        this.port = port;
        this.transport = transport;
        transport.tempo().value().markInterested();
        transport.tempo().hasAutomation().markInterested();
        transport.isPlaying().markInterested();
    }

    public enum StretchMode {
        STRETCH("stretch"),
        STRETCH_SUBBANDS("stretchSubbands"),
        SLICE("slice"),
        CYCLIC("cyclic"),
        ELASTIQUE_SOLO("elastiqueSolo"),
        ELASTIQUE("elastique"),
        ELASTIQUE_ECO("elastiqueEco"),
        ELASTIQUE_PRO("elastiquePro"),
        RAW("raw"),
        REPITCH("repitch");

        public final String wire;

        StretchMode(String wire) {
            this.wire = wire;
        }
    }

    private static final Map<String, StretchMode> MODES =
            Arrays.stream(StretchMode.values()).collect(Collectors.toMap(m -> m.wire, m -> m));

    public static final class Modes {
        final List<String> before, after;

        public Modes(List<String> before, List<String> after) {
            this.before = before;
            this.after = after;
        }
    }

    private static JsonArray modes(List<String> values) {
        JsonArray out = new JsonArray();
        for (String value : values) out.add(ClipPitch.wire(value));
        return out;
    }

    public void mode(HostOperation op, JsonObject p, Consumer<JsonObject> done) {
        StretchMode mode = MODES.get(p.get("stretchMode").getAsString());
        JsonObject ref = p.getAsJsonObject("target");
        boolean[] written = new boolean[1];
        writes.run(
                op,
                ref,
                STRETCH,
                true,
                () -> {},
                port,
                (access, write, dispatch) -> access.mode(write.clip, mode, write.check, before -> {
                    AudioClipWrite.requireAudio(before != null, STRETCH);
                    if (before.isEmpty())
                        throw Errors.notApplied(
                                Reason.UNSUPPORTED_SCOPE, "The clip has no audio events; nothing was sent.");
                    written[0] = !before.stream().allMatch(mode.name()::equals);
                    if (written[0]) dispatch.run();
                    return written[0];
                }),
                (step, write, result) -> {
                    JsonObject out;
                    if (!written[0]) {
                        out = Results.outcome(Outcome.ALREADY_MATCHED, Verification.NATIVE_READBACK);
                    } else if (result.before.size() == result.after.size()
                            && result.after.stream().allMatch(mode.name()::equals)) {
                        write.settle();
                        out = Results.outcome(Outcome.APPLIED, Verification.NATIVE_READBACK);
                    } else {
                        out = write.unresolved(
                                Reason.READBACK_MISMATCH,
                                "The audio events did not all read back in mode " + mode.wire + ".");
                    }
                    JsonObject events = new JsonObject();
                    events.add("before", modes(result.before));
                    events.add("after", modes(result.after));
                    out.add("eventStretchMode", events);
                    out.addProperty("stretchMode", mode.wire);
                    out.add("ref", ref);
                    step.result.complete(out);
                },
                done);
    }

    public void stretch(HostOperation op, JsonObject p, Consumer<JsonObject> done) {
        double tempo = p.get("tempo").getAsDouble();
        boolean keepEnd = !p.has("keepEnd") || p.get("keepEnd").getAsBoolean();
        writes.run(
                op,
                p.getAsJsonObject("target"),
                STRETCH,
                true,
                () -> {},
                port,
                (access, write, dispatch) -> access.stretch(write.clip, tempo, keepEnd, write.check, events -> {
                    admit(events);
                    dispatch.run();
                }),
                (step, write, stretched) -> {
                    JsonObject out;
                    if (stretched.matches(tempo)) {
                        write.settle();
                        out = Results.outcome(Outcome.APPLIED, Verification.NATIVE_READBACK);
                    } else
                        out = write.unresolved(
                                Reason.READBACK_MISMATCH,
                                "Set Event Tempo was sent. Readback could not confirm a length and a tempo of " + tempo
                                        + " BPM for every audio event.");
                    out.addProperty("tempo", tempo);
                    out.addProperty("keepEnd", keepEnd);
                    out.add("eventTempo", compared(stretched.before.tempo, stretched.after.tempo));
                    out.add("eventLength", compared(stretched.before.length, stretched.after.length));
                    out.add("ref", p.getAsJsonObject("target"));
                    step.result.complete(out);
                },
                done);
    }

    /**
     * clips.transform op setProjectTempo on its one target: the project tempo set to the clip's tempo, read back; the
     * batch result with the one entry.
     */
    public void project(HostOperation op, JsonObject ref, Consumer<JsonObject> done) {
        double from = transport.tempo().value().getRaw();
        // Bitwig's write also overrides tempo automation, so an equal tempo is matched only without any, stopped.
        boolean settled = !transport.isPlaying().get()
                && !transport.tempo().hasAutomation().get();
        boolean[] written = new boolean[1];
        writes.run(
                op,
                ref,
                PROJECT,
                false,
                () -> {},
                port,
                (access, write, dispatch) -> access.project(write.clip, write.check, (audio, tempo) -> {
                    AudioClipWrite.requireAudio(audio, "setProjectTempo");
                    // A clip made from an arranger range has no tempo (-1); Bitwig then leaves the project tempo.
                    if (tempo <= 0)
                        throw Errors.notApplied(
                                Reason.UNSUPPORTED_SCOPE,
                                "setProjectTempo takes a clip with a tempo of its own; this clip has none (a clip "
                                        + "copied from an arranger range has none).");
                    written[0] = !settled || Math.abs(tempo - from) > SAME_TEMPO;
                    if (written[0]) dispatch.run();
                    return written[0];
                }),
                (step, write, to) -> {
                    if (!written[0]) {
                        step.result.complete(tempoResult(
                                Results.outcome(Outcome.ALREADY_MATCHED, Verification.API_READBACK), from, to));
                        return;
                    }
                    scheduler.poll(
                            step,
                            scheduler.observeUntil(step),
                            () -> Math.abs(transport.tempo().value().getRaw() - to) <= SAME_TEMPO,
                            () -> step.result.complete(
                                    tempoResult(Results.outcome(Outcome.APPLIED, Verification.API_READBACK), from, to)),
                            () -> {
                                JsonObject out = Results.unknown();
                                out.addProperty("reason", Reason.NOT_OBSERVED.wire());
                                out.addProperty(
                                        "message",
                                        "The project tempo was sent but did not read back as " + to + " BPM; inspect "
                                                + "transport.get before anything else.");
                                step.result.complete(tempoResult(out, from, to));
                            });
                },
                entry -> {
                    entry.addProperty("op", "setProjectTempo");
                    entry.add("ref", ref);
                    Batch batch = new Batch(1);
                    batch.record(entry);
                    done.accept(batch.result());
                });
    }

    private JsonObject tempoResult(JsonObject out, double from, double to) {
        JsonObject tempo = new JsonObject();
        tempo.addProperty("from", from);
        tempo.addProperty("to", to);
        out.add("tempo", tempo);
        out.addProperty("note", AUTOMATION_NOTE);
        return out;
    }

    /** Refuses a clip Set Event Tempo would not be read back on: not audio, or no audio events. */
    static void admit(Events events) {
        AudioClipWrite.requireAudio(events != null, "clips.stretch with a tempo");
        if (events.tempo.length == 0)
            throw Errors.notApplied(Reason.UNSUPPORTED_SCOPE, "The clip has no audio events; nothing was sent.");
    }

    private static JsonObject compared(Double[] before, Double[] after) {
        JsonObject out = new JsonObject();
        out.add("before", array(before));
        out.add("after", array(after));
        return out;
    }

    private static JsonArray array(Double[] values) {
        JsonArray out = new JsonArray();
        for (Double value : values) out.add(value);
        return out;
    }
}
