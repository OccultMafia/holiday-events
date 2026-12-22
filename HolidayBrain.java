import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import net.runelite.api.Client;
import net.runelite.api.NPC;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.widgets.Widget;
import org.pureapps.api.Api;
import org.pureapps.api.util.Reachability;

/**
 * Shared machinery of every holiday event: one click per tick, a Pending for the result of each
 * click, the dialogue handler, walking and talking. Each event subclasses it with its own stages.
 *
 * Each click sets a Pending: what it should lead to (dialogue opens, a varbit flips, an item
 * arrives) and how long to wait for it. Nothing is clicked again until that happens or it times
 * out, so a click is never repeated just because the result takes a few ticks to show.
 */
public abstract class HolidayBrain {

    protected static final int W_DIALOGUE = 9;
    protected static final int W_ACTION = 8;
    protected static final int W_WALK = 6;

    /** Chatbox interfaces that mean a dialogue is up (NPC/player chathead, sprite, message box, options). */
    protected static final int[] DIALOGUE_GROUPS = {231, 217, 193, 11, 229, 219};

    protected final Main main;
    protected final Api api;
    protected final Client client;

    protected int tick;
    protected String step = "";

    // ── Pending action ───────────────────────────────────────────────────────
    protected String pendingWhat;
    protected BooleanSupplier pendingDone;
    protected int pendingDeadline;
    protected int pendingSince;
    protected final Map<String, Integer> timeouts = new HashMap<>();

    // Dialogue
    protected int dialogueClickTick = -100;
    private String lastDialogueText = "";
    private int dialogueStuckSince = -1;

    protected HolidayBrain(Main main, Api api, Client client) {
        this.main = main;
        this.api = api;
        this.client = client;
    }

    // ── What Main and the paint read ─────────────────────────────────────────

    public abstract String eventName();
    /** Progress value (a varbit, or a phase number when the event's varbit isn't known yet). */
    public abstract int stage();
    /** The stage as the paint shows it, e.g. "15 / 45". */
    public abstract String stageText();
    public String step() { return step; }
    /** Counts within the stage, e.g. "lanterns 3/8"; empty when none. */
    public abstract String progress();
    public abstract void tick(int tickCounter);
    public abstract void onChat(String text);
    /** A varbit changed (varbitId, new value). Default: ignored. */
    public void onVarbit(int varbitId, int value) {}
    public abstract String completeMessage();

    /** Script context for Claude Bridge incidents and state queries. */
    public Map<String, Object> debugState() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", eventName());
        m.put("stage", stage());
        m.put("step", step);
        m.put("progress", progress());
        m.put("pending", pendingWhat);
        m.put("timeouts", new HashMap<>(timeouts));
        return m;
    }

    // ── Hooks for the dialogue handler ───────────────────────────────────────

    /** Option texts to pick (substring match), in priority order. */
    protected abstract String[] optionPreferences();

    /** A text input box is open (riddle, code...), called every tick while it is: answer with typeInput. */
    protected abstract void answerInput();

    /** Every new dialogue line, as it first shows. */
    protected void onDialogueLine(String speaker, String text) {}

    /** No preferred option matched: called before option 1 is picked. */
    protected void onUnknownOptions(List<String> options) {}

    // ── Pending ──────────────────────────────────────────────────────────────

    protected void pending(String what, int timeoutTicks, BooleanSupplier done) {
        pendingWhat = what;
        pendingDone = done;
        pendingSince = tick;
        pendingDeadline = tick + timeoutTicks;
    }

    protected void clearPending() {
        pendingWhat = null;
        pendingDone = null;
    }

    /** True while the last click's result hasn't shown yet (the deadline moves on while still walking). */
    protected boolean waitingOnPending() {
        if (pendingDone == null) return false;
        boolean done;
        try { done = pendingDone.getAsBoolean(); } catch (Throwable t) { done = true; }
        if (done) {
            clearPending();
            return false;
        }
        boolean moving = api.player.isMoving() || api.player.isAnimating() || api.player.isInteracting();
        if (moving && pendingDeadline - tick < 3 && tick - pendingSince < 30) pendingDeadline = tick + 3;
        if (tick >= pendingDeadline) {
            int n = timeouts.merge(pendingWhat, 1, Integer::sum);
            main.info("No result from '{}' after {} ticks (timeout #{}): retrying", pendingWhat, tick - pendingSince, n);
            clearPending();
            return false;
        }
        step = "Waiting: " + pendingWhat;
        return true;
    }

    protected int timeoutsOf(String what) {
        Integer n = timeouts.get(what);
        return n == null ? 0 : n;
    }

    // ── Dialogue ─────────────────────────────────────────────────────────────

    protected boolean dialogueOpen() {
        if (api.dialogue.isOpen() || api.dialogue.isInputOpen()) return true;
        for (int g : DIALOGUE_GROUPS) {
            Widget w = client.getWidget(g, 0);
            if (w != null && !w.isHidden()) return true;
        }
        return false;
    }

    /** Handles any open dialogue. Returns true whenever one is open, so nothing else is clicked under it. */
    protected boolean handleDialogue() {
        if (api.dialogue.isInputOpen()) {
            clearPending();
            answerInput();
            return true;
        }
        if (!dialogueOpen()) {
            dialogueStuckSince = -1;
            return false;
        }
        clearPending();   // whatever we clicked has answered with a dialogue
        step = "Dialogue";

        String text = safe(api.dialogue.getText());
        if (!text.equals(lastDialogueText)) {
            lastDialogueText = text;
            dialogueStuckSince = tick;
            if (!text.isEmpty()) {
                String speaker = safe(api.dialogue.getSpeaker());
                main.info("Dialogue [{}]: {}", speaker, text);
                onDialogueLine(speaker, text);
            }
        }
        // One click per new line; the next line takes a tick to arrive.
        if (tick - dialogueClickTick < 1) return true;

        if (api.dialogue.hasOptions()) {
            if (tick - dialogueClickTick < 2) return true;
            if (!main.cursor(W_DIALOGUE)) return true;
            List<String> opts = api.dialogue.getOptions();
            String pick = null;
            for (String pref : optionPreferences()) {
                if (api.dialogue.findOption(pref) > 0) { pick = pref; break; }
            }
            if (pick == null) onUnknownOptions(opts);
            main.info("Dialogue options {} -> {}", opts, pick == null ? "option 1" : "'" + pick + "'");
            boolean ok = pick != null ? api.dialogue.chooseOption(pick) : api.dialogue.chooseOption(1);
            if (ok) dialogueClickTick = tick;
            return true;
        }
        if (api.dialogue.canContinue()) {
            if (!main.cursor(W_DIALOGUE)) return true;
            if (api.dialogue.continueDialogue()) dialogueClickTick = tick;
            return true;
        }
        // Open but no continue button found: the line is still being shown, or a box PureApi doesn't
        // know. Give it 3 ticks, then click any "continue" widget, then press space.
        if (dialogueStuckSince >= 0 && tick - dialogueStuckSince >= 3 && tick - dialogueClickTick >= 3) {
            if (!main.cursor(W_DIALOGUE)) return true;
            Optional<Widget> cont = continueWidget();
            if (cont.isPresent()) {
                main.info("Dialogue: clicking '{}' widget", safe(cont.get().getText()));
                api.widgets.interact(cont.get(), "Continue");
            } else {
                main.info("Dialogue: no continue button found - pressing space");
                api.keyboard.type(" ");
            }
            dialogueClickTick = tick;
        }
        return true;
    }

    private Optional<Widget> continueWidget() {
        for (int g : DIALOGUE_GROUPS) {
            List<Widget> l = api.widgets.query().group(g).visible().textContains("continue").list();
            if (!l.isEmpty()) return Optional.of(l.get(0));
        }
        return Optional.empty();
    }

    /** Types an answer into the open input box, at most once every 3 ticks. True when it was sent. */
    protected boolean typeInput(String answer) {
        if (tick - dialogueClickTick < 3) return false;
        if (!main.cursor(W_DIALOGUE)) return false;
        main.info("Entering '{}'", answer);
        if (!api.dialogue.enterText(answer)) api.keyboard.typeAndEnter(answer);
        dialogueClickTick = tick;
        return true;
    }

    // ── Moving and talking ───────────────────────────────────────────────────

    protected void talkTo(Optional<NPC> npc, WorldPoint fallback) {
        if (!npc.isPresent()) { walk(fallback); return; }
        NPC n = npc.get();
        if (!Reachability.canReach(n)) { walk(n.getWorldLocation()); return; }
        if (!main.cursor(W_ACTION)) return;
        if (api.npcs.interact(n, "Talk-to")) {
            main.info("Talk-to {} ({}) at {}", n.getName(), n.getId(), n.getWorldLocation());
            pending("Talk-to " + n.getName(), 6, this::dialogueOpen);
        }
    }

    protected void walk(WorldPoint tile) {
        if (main.walking()) return;
        WorldPoint me = api.player.getWorldLocation();
        if (me != null && me.distanceTo(tile) <= 1) return;
        if (!main.cursor(W_WALK)) return;
        main.info("Walk to {}", tile);
        api.walker.walkTo(tile);
        pending("Walk to " + tile.getX() + "," + tile.getY(), 2, () -> api.walker.isWalking());
    }

    protected boolean near(WorldPoint tile, int dist) {
        WorldPoint me = api.player.getWorldLocation();
        return me != null && me.getPlane() == tile.getPlane() && me.distanceTo(tile) <= dist;
    }

    protected void fail(String reason) {
        step = reason;
        main.fail(reason);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    protected String itemName(int id) {
        try { return client.getItemDefinition(id).getName(); } catch (Throwable t) { return "item " + id; }
    }

    protected static boolean hasAction(Widget w, String action) {
        String[] a = w.getActions();
        if (a == null) return false;
        for (String s : a) if (s != null && s.equalsIgnoreCase(action)) return true;
        return false;
    }

    protected static String safe(String s) { return s == null ? "" : s; }
}
