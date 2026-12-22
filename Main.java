import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.inject.Inject;

import net.runelite.api.ChatMessageType;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.ClientTick;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.VarbitChanged;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.game.ItemManager;
import net.runelite.client.util.Text;
import org.pureapps.api.AutoRun;
import org.pureapps.api.input.IdleInput;
import org.pureapps.api.scripts.Script;
import org.pureapps.api.scripts.ScriptManifest;

import claudebridge.ClaudeBridge;

@ScriptManifest(name = "Holiday Events", version = "1.1",
    description = "Completes OSRS holiday events: pick one in the Event drop-down (Christmas 2026 - A Change of "
        + "Claus, Halloween 2026 - All trick, no treats). Optional pairing: several clients share one human-like "
        + "cursor over file IPC. Claude Bridge for new events. Needs Trusted.")
public class Main extends Script {

    @Inject private HolidayEventsConfig config;
    @Inject private IdleInput idleInput;
    @Inject private ItemManager itemManager;
    @Inject private ConfigManager configManager;

    private IpcStore ipc;                 // null when solo (blank Pair ID)
    CursorFlow cursorFlow;                // null when solo
    private HolidayBrain brain;
    private ClaudeBridge bridge;          // null when turned off or not trusted
    private String lastBridgeMark = "";
    private AutoRun autoRun;
    private Map<Integer, IpcStore.MemberState> members = Collections.emptyMap();

    int slot;
    long scriptStartTime;
    private int tickCounter = 0;
    private int writeFailures = 0;
    private boolean finished = false;

    @Override
    public void onStart() {
        scriptStartTime = System.currentTimeMillis();
        String pairId = config.pairId() == null ? "" : config.pairId().trim();
        slot = Math.max(1, Math.min(8, config.memberSlot()));
        HolidayEvent event = config.event() == null ? HolidayEvent.CHRISTMAS_2026 : config.event();
        if (event == HolidayEvent.HALLOWEEN_2026) {
            brain = new HalloweenBrain(this, api, client, config, itemManager);
        } else {
            brain = new ChristmasBrain(this, api, client, config);   // reads christmasReset first
            if (config.christmasReset()) configManager.setConfiguration("holidayevents", "christmasReset", false);
        }
        startBridge();
        autoRun = new AutoRun("HolidayEvents").range(20, 50);

        if (!pairId.isEmpty()) {
            ipc = new IpcStore(pairId, slot);
            try {
                ipc.ensureAvailable();
                String taken = ipc.slotTakenBy(playerName(), 5_000L);
                if (taken != null) {
                    log("Member slot {} of pair '{}' is already used by {}: give each client its own slot", slot, pairId, taken);
                    stop();
                    return;
                }
            } catch (Throwable t) {
                log("Pairing needs file access: mark this script Trusted on its Scripter page ({})", t.toString());
                stop();
                return;
            }
            cursorFlow = new CursorFlow(api, client, config, this, idleInput);
            log("Paired: pair='{}' slot={} ipc={} cursorFlow={}", pairId, slot, ipc.getBaseDir(), config.cursorFlowEnabled());
        } else {
            log("Solo run (no Pair ID)");
        }

        addOverlay(new ScriptPaint(this, config));
        log("Holiday Events: {} started", brain.eventName());
    }

    private void startBridge() {
        if (!config.claudeBridge()) return;
        try {
            bridge = new ClaudeBridge("holiday-events", client, line -> log("{}", line))
                .noProgressTicks(150)
                .state(this::bridgeState)
                .dialogue(() -> {
                    if (!api.dialogue.isOpen()) return null;
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("speaker", api.dialogue.getSpeaker());
                    d.put("text", api.dialogue.getText());
                    d.put("options", api.dialogue.getOptions());
                    return d;
                });
            if (config.rebuildCache()) {
                configManager.setConfiguration("holidayevents", "rebuildCache", false);
                bridge.dumpCache();
                log("Claude Bridge: rebuilding the cache index");
            }
        } catch (Throwable t) {
            bridge = null;
            log("Claude Bridge off: it needs file access, mark this script Trusted ({})", t.toString());
        }
    }

    private Map<String, Object> bridgeState() {
        Map<String, Object> m = brain == null ? new LinkedHashMap<>() : brain.debugState();
        m.put("slot", slot);
        m.put("paired", ipc != null);
        return m;
    }

    /** Writes a Claude Bridge incident (throttled per trigger); just logs when the bridge is off. */
    public void incident(String trigger, String summary) {
        log("Incident {}: {}", trigger, summary);
        if (bridge != null) bridge.incident(trigger, summary, null);
    }

    @Override
    public void onLoop() {
        if (finished) return;
        tickCounter++;
        if (bridge != null) {
            bridge.tick();
        }

        if (ipc != null) members = ipc.readMembers();
        if (client.getGameState() == GameState.LOGGED_IN) {
            runTick();
        }
        if (cursorFlow != null) cursorFlow.afterBrain();
        publishNow();
    }

    private void runTick() {
        if (cursorFlow != null) cursorFlow.onLoop(tickCounter, members);
        boolean held = cursorFlow == null || cursorFlow.isHeld();
        if (held && autoRun != null) autoRun.tick(api);   // the run orb is a click too
        try {
            brain.tick(tickCounter);
        } catch (RuntimeException e) {
            if (bridge != null) bridge.error(e);
            throw e;
        }
        String s = brain.step();
        String mark = brain.stageText() + "|" + brain.progress();
        if (bridge != null && !mark.equals(lastBridgeMark)) {
            lastBridgeMark = mark;
            bridge.progress();
        }
        String prog = brain.progress();
        if (!prog.isEmpty()) s = s + " [" + prog + "]";
        if (cursorFlow != null && cursorFlow.enabled()) s = s + " {" + cursorFlow.describe() + "}";
        if (bridge != null && bridge.dumping()) s = s + " (cache index " + bridge.dumpProgress() + ")";
        status(s);
    }

    // ── Cursor helpers used by the brain ─────────────────────────────────────

    /** True when this client may click now; otherwise asks the pair for the cursor. Always true solo. */
    public boolean cursor(int weight) {
        return cursorFlow == null || cursorFlow.request(weight);
    }

    /** Our walk (or the walk click run out after a cursor hand-off) is still going. */
    public boolean walking() {
        return api.walker.isWalking() || (cursorFlow != null && cursorFlow.coasting());
    }

    // ── IPC ──────────────────────────────────────────────────────────────────

    void publishNow() {
        if (ipc == null) return;
        IpcStore.Payload p = new IpcStore.Payload();
        p.slot = slot;
        p.player = playerName();
        p.stage = brain == null ? 0 : brain.stage();
        p.tick = tickCounter;
        p.lastUpdatedEpochMs = System.currentTimeMillis();
        if (cursorFlow != null) cursorFlow.fill(p);
        try {
            ipc.writeOwn(p);
            if (cursorFlow != null) cursorFlow.onPublished(p);
        } catch (Throwable t) {
            if (writeFailures++ % 20 == 0) log("IPC write failed: {}", t.toString());
        }
    }

    Map<Integer, IpcStore.MemberState> refreshMembers() {
        if (ipc != null) members = ipc.readMembers();
        return members;
    }

    public Map<Integer, IpcStore.MemberState> members() { return members; }
    public HolidayBrain brain() { return brain; }

    public void info(String format, Object... args) {
        log(format, args);
        if (bridge != null) bridge.log(format(format, args));
    }

    /** SLF4J-style {} formatting, for the bridge's copy of the log. */
    private static String format(String f, Object... args) {
        StringBuilder sb = new StringBuilder();
        int a = 0, i = 0;
        while (i < f.length()) {
            int j = f.indexOf("{}", i);
            if (j < 0 || a >= args.length) { sb.append(f, i, f.length()); break; }
            sb.append(f, i, j).append(args[a++]);
            i = j + 2;
        }
        return sb.toString();
    }

    // ── Ending ───────────────────────────────────────────────────────────────

    void complete() {
        if (finished) return;
        finished = true;
        long secs = (System.currentTimeMillis() - scriptStartTime) / 1000;
        info("{} in {}m {}s", brain.completeMessage(), secs / 60, secs % 60);
        status("Complete");
        stop();
    }

    void fail(String reason) {
        if (finished) return;
        finished = true;
        info("Stopping: {}", reason);
        status("Stopped: " + reason);
        stop();
    }

    @Override
    public void onStop() {
        if (cursorFlow != null) cursorFlow.onStop();
        try { if (api.walker.isWalking()) api.walker.cancel(); } catch (Throwable ignored) {}
        if (ipc != null) ipc.deleteOwn();
        log("Stopped at stage {}", brain == null ? "-" : brain.stageText());
        if (bridge != null) bridge.close();
    }

    // ── Events ───────────────────────────────────────────────────────────────

    @Subscribe
    public void onClientTick(ClientTick e) {
        if (cursorFlow != null && !finished) cursorFlow.onClientTick();
    }

    /** While the combination lock is open, log every menu click (the script's and the player's) to compare them. */
    @Subscribe
    public void onMenuOptionClicked(MenuOptionClicked e) {
        if (!CombinationLock.open(client)) return;
        info("Menu click: option='{}' target='{}' action={} id={} param0={} param1={} itemId={} widget={}",
            e.getMenuOption(), Text.removeTags(e.getMenuTarget()), e.getMenuAction(), e.getId(),
            e.getParam0(), e.getParam1(), e.getItemId(),
            e.getWidget() == null ? "-" : (e.getWidget().getId() >>> 16) + "." + (e.getWidget().getId() & 0xFFFF) + "[" + e.getWidget().getIndex() + "]");
    }

    @Subscribe
    public void onVarbitChanged(VarbitChanged e) {
        if (brain == null || finished || e.getVarbitId() < 0) return;
        brain.onVarbit(e.getVarbitId(), e.getValue());
    }

    @Subscribe
    public void onChatMessage(ChatMessage e) {
        if (brain == null) return;
        ChatMessageType t = e.getType();
        if (t != ChatMessageType.GAMEMESSAGE && t != ChatMessageType.DIALOG && t != ChatMessageType.MESBOX
            && t != ChatMessageType.SPAM) return;
        brain.onChat(Text.removeTags(e.getMessage()));
    }

    private String playerName() {
        Player p = client.getLocalPlayer();
        String n = p == null ? null : p.getName();
        return n == null ? "" : n.replace(' ', ' ');
    }
}
