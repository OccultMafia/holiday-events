import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;

import net.runelite.api.Client;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.ObjectComposition;
import net.runelite.api.Player;
import net.runelite.api.TileObject;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.widgets.Widget;
import org.pureapps.api.Api;
import org.pureapps.api.util.Reachability;

/**
 * The 2026 Christmas event ("A Change of Claus"). Its progress varbit isn't known yet, so the
 * phase is worked out from the inventory (letter, presents, magic dust) and from flags set by what
 * the game says (dialogue lines and game messages from the wiki transcript). The flags are saved
 * per account in ~/.runelite/holidayevents/, so a restart picks up where the last run was.
 *
 * Anything it can't handle (an unknown interface on the Box of presents, options none of the
 * transcript lines match, a thing it can't find) is written as a Claude Bridge incident.
 */
public final class ChristmasBrain extends HolidayBrain {

    public enum Phase {
        START("Start the event"),
        DECORATE("Decoration boxes"),
        LETTER("Get Santa's letter"),
        BOX("Box of presents"),
        DELIVER("Deliver presents"),
        REPORT("Report deliveries"),
        SQUARE("Get magic dust"),
        DUST("Dust the minions"),
        FINISH("Claim the reward"),
        DONE("Complete");

        final String label;
        Phase(String label) { this.label = label; }
    }

    private final HolidayEventsConfig config;
    private final CombinationLock lock;

    // ── Saved flags ──────────────────────────────────────────────────────────
    private boolean started, decorationsDone, presentsTaken, minionsCalled, dustTalked, minionsGone;
    private final Set<String> delivered = new TreeSet<>();
    private final Set<String> minionsDone = new TreeSet<>();
    private Path saveFile;
    private boolean loaded;
    private final boolean resetOnLoad;

    // ── Run state ────────────────────────────────────────────────────────────
    private Phase lastPhase;
    private Phase cachedPhase = Phase.START;   // worked out once a tick, read by the paint
    private boolean completeSeen;
    private String lastObserved = "";
    private int lastObservedTick = -100;
    private final Map<WorldPoint, Integer> boxTries = new HashMap<>();
    private final Map<Integer, Boolean> decorationIds = new HashMap<>();
    private final Map<String, Integer> gives = new HashMap<>();
    private final Set<WorldPoint> triedBoxes = new HashSet<>();
    private int decoSpot = 0;
    private int decoLeftHints = 0;      // "decorations left" hints with no box clicked since the one before
    private int boxesSinceHint = 1;     // the first hint (often at the start talk) never counts as empty
    private int lastDecoHintTick = -100;
    private int notStartedSeen = 0;
    private int antiSpot = 0;
    private final Map<Phase, Integer> antiTalks = new HashMap<>();
    private int boxClicks = 0;
    private int codeTries = 0;
    private int codeWrong = 0;
    private Set<Integer> boxBaseline;   // interfaces open just before the last Box of presents click
    private ChristmasData.Child deliverTarget;
    private ChristmasData.Minion dustTarget;
    private final Map<ChristmasData.Minion, Integer> minionLookTicks = new HashMap<>();

    // ── Discovery (pin these in ChristmasData once seen) ─────────────────────
    private final Set<String> idsSeen = new TreeSet<>();
    private final Deque<String> varbitLog = new ArrayDeque<>();
    private final Map<Integer, Integer> varbitChanges = new HashMap<>();

    private static final int VARBIT_NOISE = 40;   // stop logging a varbit after this many changes

    public ChristmasBrain(Main main, Api api, Client client, HolidayEventsConfig config) {
        super(main, api, client);
        this.config = config;
        this.lock = new CombinationLock(main, api, client);
        this.resetOnLoad = config.christmasReset();
    }

    @Override public String eventName() { return "Christmas 2026"; }
    @Override public int stage() { return cachedPhase.ordinal(); }
    @Override public String stageText() {
        if (lastPhase == null) return "Loading saved progress";
        return cachedPhase.label + " (" + cachedPhase.ordinal() + "/" + Phase.DONE.ordinal() + ")"; }
    @Override public String completeMessage() { return "Christmas event complete (A Change of Claus)"; }

    @Override
    public String progress() {
        switch (cachedPhase) {
            case DECORATE: return "boxes opened " + triedBoxes.size() + "/4";
            case DELIVER: return "presents " + delivered.size() + "/3";
            case DUST: return "minions " + minionsDone.size() + "/3";
            default: return "";
        }
    }

    // ── Phase ────────────────────────────────────────────────────────────────

    private Phase phase() {
        if (completeSeen) return Phase.DONE;
        if (minionsGone || minionsDone.size() >= ChristmasData.Minion.values().length) return Phase.FINISH;
        if (holds(ChristmasData.MAGIC_DUST)) return Phase.DUST;
        if (presentsHeld() > 0) return Phase.DELIVER;
        if (minionsCalled) return Phase.SQUARE;
        if (presentsTaken) return Phase.REPORT;
        if (decorationsDone || holds(ChristmasData.LETTER)) return holds(ChristmasData.LETTER) ? Phase.BOX : Phase.LETTER;
        if (started) return Phase.DECORATE;
        return Phase.START;
    }

    // ── Events ───────────────────────────────────────────────────────────────

    @Override
    public void onChat(String text) {
        observe("", text);
    }

    @Override
    protected void onDialogueLine(String speaker, String text) {
        observe(speaker, text);
    }

    private void observe(String speaker, String text) {
        if (text == null || text.isEmpty()) return;
        String t = text.toLowerCase();
        // A dialogue line also shows up as a DIALOG/MESBOX chat message: count it once.
        String bare = t.contains("|") ? t.substring(t.indexOf('|') + 1).trim() : t.trim();
        if (bare.equals(lastObserved) && tick - lastObservedTick <= 3) return;
        lastObserved = bare;
        lastObservedTick = tick;
        int hash = flagsHash();

        if (t.contains(ChristmasData.NOT_STARTED)) {
            started = false;
            notStartedSeen++;
            main.info("A box says the event isn't started yet ({}x)", notStartedSeen);
        }
        if (t.contains(ChristmasData.STARTED) || t.contains(ChristmasData.DECORATIONS_LEFT)) started = true;
        if (t.contains(ChristmasData.DECORATIONS_LEFT) && tick - lastDecoHintTick > 5) {
            // The line comes twice (dialogue and chat, spaced differently): count it once.
            lastDecoHintTick = tick;
            // A box marked done may not have been set up: look at every box again.
            decoLeftHints = boxesSinceHint == 0 ? decoLeftHints + 1 : 0;
            main.info("Anti-Santa says decorations are left ({} box clicks since the last hint): retrying every box",
                boxesSinceHint);
            boxesSinceHint = 0;
            triedBoxes.clear();
            boxTries.clear();
            decorationIds.clear();
            decoSpot = 0;
        }
        if (t.contains(ChristmasData.DECORATIONS_DONE)) { started = true; decorationsDone = true; }
        if (t.contains(ChristmasData.PRESENTS_TAKEN) || t.contains(ChristmasData.PRESENTS_ALL_TAKEN)) {
            started = true; decorationsDone = true; presentsTaken = true;
        }
        if (t.contains(ChristmasData.CODE_WRONG)) {
            codeWrong++;
            main.info("Box of presents: code rejected ({}x)", codeWrong);
        }
        if (t.contains(ChristmasData.DELIVERED) && deliverTarget != null) {
            delivered.add(deliverTarget.npc);
            main.info("Delivered {} to {}", deliverTarget.present, deliverTarget.npc);
        }
        if (t.contains(ChristmasData.DELIVERIES_DONE) || t.contains(ChristmasData.MINIONS_INVADE)
                || t.contains(ChristmasData.MINIONS_CALLED)) {
            started = true; decorationsDone = true; presentsTaken = true; minionsCalled = true;
        }
        if (t.contains(ChristmasData.DUST_GIVEN) || t.contains(ChristmasData.DUST_WHERE)) {
            minionsCalled = true; dustTalked = true;
        }
        for (ChristmasData.Minion m : ChristmasData.Minion.values()) {
            if (t.contains(m.goneLine) && minionsDone.add(m.npc)) main.info("{} sent home ('{}')", m.npc, text);
        }
        if (t.contains(ChristmasData.MINIONS_GONE) || t.contains(ChristmasData.RETREAT)) minionsGone = true;
        if (t.contains(ChristmasData.COMPLETE_1) || t.contains(ChristmasData.COMPLETE_2) || t.contains(ChristmasData.COMPLETE_3)) {
            if (!completeSeen) main.info("Completion line seen: '{}'", text);
            completeSeen = true;
        }
        if (flagsHash() != hash) save();

        Matcher m = ChristmasData.SLOTS_NEEDED.matcher(text);
        if (m.find()) { fail("Free " + m.group(1) + " more inventory slots for the Christmas rewards, then start again"); return; }
        for (String full : ChristmasData.NO_SPACE) {
            if (t.contains(full)) { fail("Inventory full: free some slots for the event items, then start again"); return; }
        }
    }

    @Override
    public void onVarbit(int varbitId, int value) {
        if (!config.logVarbits()) return;
        int n = varbitChanges.merge(varbitId, 1, Integer::sum);
        if (n > VARBIT_NOISE) return;
        String line = "varbit " + varbitId + "=" + value + " @" + cachedPhase.name();
        varbitLog.addLast(line);
        while (varbitLog.size() > 25) varbitLog.removeFirst();
        main.info("Var change: {}{}", line, n == VARBIT_NOISE ? " (noisy: no more logging for it)" : "");
    }

    @Override
    protected String[] optionPreferences() { return ChristmasData.OPTIONS; }

    @Override
    protected void onUnknownOptions(List<String> options) {
        main.incident("unknown_options", "Christmas " + cachedPhase.name() + ": none of the transcript lines match the options "
            + options + "; picked option 1");
    }

    private String code() {
        return config.christmasCode() == null || config.christmasCode().trim().isEmpty()
            ? ChristmasData.DEFAULT_CODE : config.christmasCode().trim().toUpperCase();
    }

    @Override
    protected void answerInput() {
        String code = code();
        if (codeWrong >= 2) { fail("The Box of presents rejected the code " + code + " twice: check the code in the settings"); return; }
        if (codeTries >= 3) { stuck("Typed the code " + code + " " + codeTries + " times and the input box is still open"); return; }
        step = "Enter code " + code;
        if (typeInput(code)) codeTries++;
    }

    // ── Tick ─────────────────────────────────────────────────────────────────

    @Override
    public void tick(int tickCounter) {
        tick = tickCounter;
        if (!loaded && !load()) { step = "Waiting for the player"; return; }
        if (!presentsTaken && presentsHeld() > 0) {
            presentsTaken = true; decorationsDone = true; started = true;
            save();
        }
        syncFromVarbit();

        Phase phase = phase();
        cachedPhase = phase;
        if (phase != lastPhase) {
            main.info("Phase {} -> {} (flags {})", lastPhase, phase, flags());
            lastPhase = phase;
            clearPending();
        }

        if (phase == Phase.DONE && !dialogueOpen()) { step = "Complete"; main.complete(); return; }
        if (api.player.inCutscene()) { step = "Cutscene"; clearPending(); return; }
        if (handleDialogue()) return;
        if (CombinationLock.open(client)) {
            clearPending();
            step = "Combination lock: " + code();
            String problem = lock.tick(tick, code());
            if (problem != null) stuck("Box of presents lock: " + problem);
            return;
        }
        trackDust();
        if (waitingOnPending()) return;
        if (main.walking()) { step = "Walking: " + step.replace("Walking: ", ""); return; }

        WorldPoint me = api.player.getWorldLocation();
        if (me != null && !ChristmasData.inVarrock(me) && phase != Phase.DONE) {
            step = "Walk to Varrock square";
            walk(ChristmasData.SQUARE);
            return;
        }

        switch (phase) {
            case START:
                if (needSlots(1)) return;
                if (talks(phase) >= 3) {
                    main.info("Talked to Anti-Santa {} times and no start line seen: trying the boxes", talks(phase));
                    started = true;
                    save();
                    return;
                }
                talkAnti(phase, "start", ChristmasData.PALACE_GATE);
                return;
            case DECORATE:
                decorate();
                return;
            case LETTER:
                if (needSlots(1)) return;
                if (talks(phase) >= 3) { stuck("Anti-Santa gave no letter after " + talks(phase) + " talks"); return; }
                talkAnti(phase, "letter", ChristmasData.STORE_NORTH);
                return;
            case BOX:
                presentBox();
                return;
            case DELIVER:
                deliver();
                return;
            case REPORT:
                if (talks(phase) >= 3) {
                    main.info("No invasion line after {} talks: going to the square", talks(phase));
                    minionsCalled = true;
                    save();
                    return;
                }
                talkAnti(phase, "presents delivered", ChristmasData.ANGELA_HOUSE);
                return;
            case SQUARE:
                if (needSlots(1)) return;
                if (talks(phase) >= 3) { stuck("Anti-Santa gave no magic dust after " + talks(phase) + " talks"); return; }
                talkAnti(phase, "magic dust", ChristmasData.SQUARE);
                return;
            case DUST:
                dustMinions();
                return;
            case FINISH:
                if (talks(phase) >= 3) { stuck("No completion line after " + talks(phase) + " talks to Anti-Santa"); return; }
                talkAnti(phase, "reward", ChristmasData.SQUARE);
                return;
            default:
                step = "Waiting (" + phase + ")";
        }
    }

    // ── Anti-Santa ───────────────────────────────────────────────────────────

    private static final WorldPoint[] ANTI_SPOTS = {
        ChristmasData.SQUARE, ChristmasData.PALACE_GATE, ChristmasData.STORE_NORTH, ChristmasData.ANGELA_HOUSE,
    };

    private int talks(Phase p) {
        Integer n = antiTalks.get(p);
        return n == null ? 0 : n;
    }

    private void talkAnti(Phase phase, String why, WorldPoint hint) {
        step = "Talk to Anti-Santa (" + why + ")";
        Optional<NPC> n = api.npcs.search().withName(ChristmasData.ANTI_SANTA).nearestReachable();
        if (n.isPresent()) {
            seen("npc", n.get().getName(), n.get().getId(), n.get().getWorldLocation());
            antiSpot = 0;   // found: the next phase's search starts at its own hint again
            boolean wasPending = pendingDone != null;
            talkTo(n, hint);
            if (!wasPending && pendingWhat != null && pendingWhat.startsWith("Talk-to")) antiTalks.merge(phase, 1, Integer::sum);
            return;
        }
        // Not in the loaded scene: try the hint first, then every place he has been seen at.
        WorldPoint target = antiSpot == 0 ? hint : ANTI_SPOTS[(antiSpot - 1) % ANTI_SPOTS.length];
        if (near(target, 3)) {
            antiSpot++;
            if (antiSpot > ANTI_SPOTS.length * 2) { stuck("Anti-Santa not found anywhere in Varrock"); return; }
            target = ANTI_SPOTS[(antiSpot - 1) % ANTI_SPOTS.length];
        }
        step = step + " - looking for him";
        walk(target);
    }

    // ── Decorations ──────────────────────────────────────────────────────────

    private void decorate() {
        if (notStartedSeen >= 2) { stuck("The decoration boxes still say the event isn't started"); return; }
        TileObject box = nextDecorationBox();
        if (box != null) {
            final WorldPoint tile = box.getWorldLocation();
            final ObjectComposition comp = composition(box.getId());
            final String sig = signature(comp);
            String name = comp == null ? "?" : comp.getName();
            seen("object", name, box.getId(), tile);
            step = "Open " + name + " at " + tile.getX() + "," + tile.getY();
            if (!Reachability.canReach(box)) { walk(tile); return; }
            String action = boxAction(comp);
            if (!main.cursor(W_ACTION)) return;
            if (api.objects.interact(box, action)) {
                int tries = boxTries.merge(tile, 1, Integer::sum);
                boxesSinceHint++;
                main.info("{} '{}' ({}) at {} [{}] (click {})", action, name, box.getId(), tile, sig, tries);
                if (tries >= 3) {
                    main.info("Box at {} clicked {} times with no change: skipping it", tile, tries);
                    triedBoxes.add(tile);
                }
                pending("Open decoration box", 8, () -> {
                    boolean ok = dialogueOpen() || boxSetUpAt(tile);
                    if (ok) { triedBoxes.add(tile); decorationIds.clear(); }
                    return ok;
                });
            }
            return;
        }
        // None in view: walk the four spots, then ask Anti-Santa what's left.
        if (decoSpot < ChristmasData.DECORATION_SPOTS.length) {
            WorldPoint p = ChristmasData.DECORATION_SPOTS[decoSpot];
            step = "Looking for decoration boxes (spot " + (decoSpot + 1) + "/4)";
            if (near(p, 3)) {
                // At a wiki spot and nothing matched: tell the watcher now, with what the scene does hold.
                if (triedBoxes.isEmpty()) {
                    main.incident("decorations_not_found", "Christmas DECORATE: no decoration box matched at spot "
                        + (decoSpot + 1) + " " + p + "; decoration-like things in the scene: " + decorScan());
                }
                decoSpot++;
                return;
            }
            walk(p);
            return;
        }
        if (talks(Phase.DECORATE) >= 5) {
            stuck("Asked Anti-Santa " + talks(Phase.DECORATE) + " times about the decorations without an answer the script knows");
            return;
        }
        if (decoLeftHints >= 2) {
            stuck("Anti-Santa says decorations are left but no decoration box is left to click (" + decoLeftHints
                + " hints with no box between)");
            return;
        }
        talkAnti(Phase.DECORATE, "decorations done?", ChristmasData.STORE_NORTH);
        if (pendingWhat != null && pendingWhat.startsWith("Talk-to")) decoSpot = 0;   // look again after his answer
    }

    /** The nearest decoration box not opened yet, or null. */
    private TileObject nextDecorationBox() {
        WorldPoint me = api.player.getWorldLocation();
        TileObject best = null;
        int bestD = Integer.MAX_VALUE;
        for (TileObject o : api.objects.searchAll().list()) {
            WorldPoint p = o.getWorldLocation();
            if (!ChristmasData.inVarrock(p) || triedBoxes.contains(p)) continue;
            Boolean deco = decorationIds.get(o.getId());
            if (deco == null) {
                ObjectComposition c = composition(o.getId());
                deco = c != null && isDecorationBox(c);
                decorationIds.put(o.getId(), deco);   // multiloc forms change: cleared when a box opens
            }
            if (!deco) continue;
            int d = me == null ? 0 : me.distanceTo(p);
            if (d < bestD) { bestD = d; best = o; }
        }
        return best;
    }

    private static boolean isDecorationBox(ObjectComposition c) {
        String name = c.getName();
        if (name == null || name.equals("null") || name.equalsIgnoreCase(ChristmasData.BOX_OF_PRESENTS)) return false;
        if (!ChristmasData.DECORATION_NAME.matcher(name.trim()).matches()) return false;
        String[] actions = c.getActions();
        if (actions == null) return false;
        for (String a : actions) {
            if (a != null && !a.isEmpty() && !a.equalsIgnoreCase("Examine")) return true;
        }
        return false;
    }

    /** Everything in the scene whose name looks festive or box-like, with its actions (for incidents). */
    private List<String> decorScan() {
        java.util.regex.Pattern like = java.util.regex.Pattern.compile("(?i).*(decor|box|crate|christmas|festive|present|tinsel|bauble|wreath).*");
        Set<String> out = new java.util.LinkedHashSet<>();
        for (TileObject o : api.objects.searchAll().list()) {
            if (!ChristmasData.inVarrock(o.getWorldLocation())) continue;
            ObjectComposition c = composition(o.getId());
            if (c == null || c.getName() == null || !like.matcher(c.getName()).matches()) continue;
            out.add("object '" + c.getName() + "' id=" + o.getId() + " actions=" + actionsOf(c.getActions())
                + " at " + o.getWorldLocation().getX() + "," + o.getWorldLocation().getY());
            if (out.size() >= 40) break;
        }
        for (NPC n : api.npcs.search().list()) {
            String nm = n.getName();
            if (nm == null || !like.matcher(nm).matches()) continue;
            String[] acts = n.getComposition() == null ? null : n.getComposition().getActions();
            out.add("npc '" + nm + "' id=" + n.getId() + " actions=" + actionsOf(acts)
                + " at " + n.getWorldLocation().getX() + "," + n.getWorldLocation().getY());
        }
        return new ArrayList<>(out);
    }

    private static String actionsOf(String[] a) {
        List<String> l = new ArrayList<>();
        if (a != null) for (String x : a) if (x != null && !x.isEmpty()) l.add(x);
        return l.toString();
    }

    private static String boxAction(ObjectComposition c) {
        String[] actions = c == null ? null : c.getActions();
        if (actions != null) {
            for (String want : ChristmasData.BOX_ACTIONS) {
                for (String a : actions) if (a != null && a.equalsIgnoreCase(want)) return a;
            }
            for (String a : actions) if (a != null && !a.equalsIgnoreCase("Examine")) return a;
        }
        return "Open";
    }

    // ── Box of presents ──────────────────────────────────────────────────────

    private void presentBox() {
        if (needSlots(3)) return;
        Set<Integer> opened = newInterfaces();
        opened.remove(CombinationLock.GROUP);
        if (!opened.isEmpty()) {
            stuck("The Box of presents opened interface(s) " + opened + " the script doesn't know: the code "
                + ChristmasData.DEFAULT_CODE + " has to be entered there");
            return;
        }
        if (boxClicks >= 4) { stuck("Clicked the Box of presents " + boxClicks + " times and got no presents (code tries " + codeTries + ")"); return; }
        Optional<TileObject> box = api.objects.searchAll().withName(ChristmasData.BOX_OF_PRESENTS).nearestReachable();
        step = "Open the Box of presents";
        if (!box.isPresent()) {
            if (near(ChristmasData.PRESENT_BOX, 4)) { stuck("No 'Box of presents' in the scene east of the square"); return; }
            walk(ChristmasData.PRESENT_BOX);
            return;
        }
        TileObject b = box.get();
        ObjectComposition comp = composition(b.getId());
        seen("object", ChristmasData.BOX_OF_PRESENTS, b.getId(), b.getWorldLocation());
        if (!Reachability.canReach(b)) { walk(b.getWorldLocation()); return; }
        String action = presentBoxAction(comp);
        if (!main.cursor(W_ACTION)) return;
        Set<Integer> before = visibleGroups();
        if (api.objects.interact(b, action)) {
            boxBaseline = before;
            boxClicks++;
            main.info("{} Box of presents ({}) at {} (click {})", action, b.getId(), b.getWorldLocation(), boxClicks);
            pending("Open the Box of presents", 8, () -> dialogueOpen() || presentsHeld() > 0 || !newInterfaces().isEmpty());
        }
    }

    private static String presentBoxAction(ObjectComposition c) {
        String[] actions = c == null ? null : c.getActions();
        if (actions != null) {
            for (String want : new String[] {"Open", "Unlock", "Enter-code", "Search", "Take-from"}) {
                for (String a : actions) if (a != null && a.equalsIgnoreCase(want)) return a;
            }
            for (String a : actions) if (a != null && !a.equalsIgnoreCase("Examine")) return a;
        }
        return "Open";
    }

    // ── Deliveries ───────────────────────────────────────────────────────────

    private void deliver() {
        WorldPoint me = api.player.getWorldLocation();
        ChristmasData.Child target = null;
        int bestD = Integer.MAX_VALUE;
        for (ChristmasData.Child c : ChristmasData.Child.values()) {
            if (itemId(c.present) < 0) continue;
            int d = me == null ? 0 : me.distanceTo(c.tile);
            if (d < bestD) { bestD = d; target = c; }
        }
        if (target == null) { step = "Presents done"; return; }
        final ChristmasData.Child child = target;
        step = "Give " + child.present + " to " + child.npc;
        Optional<NPC> npc = api.npcs.search().withName(child.npc).nearestReachable();
        if (!npc.isPresent()) {
            if (near(child.tile, 3)) { stuck(child.npc + " is not near the wiki's map pin " + child.tile); return; }
            walk(child.tile);
            return;
        }
        NPC n = npc.get();
        seen("npc", child.npc, n.getId(), n.getWorldLocation());
        if (!Reachability.canReach(n)) { walk(n.getWorldLocation()); return; }
        final int presentId = itemId(child.present);
        final String what = "Give present to " + child.npc;
        if (timeoutsOf(what) >= 4 || gives.getOrDefault(child.npc, 0) >= 4) {
            stuck("Gave the " + child.present + " to " + child.npc + " " + gives.getOrDefault(child.npc, 0)
                + " times and still hold it (wrong child for this colour?)");
            return;
        }
        if (!main.cursor(W_ACTION)) return;
        deliverTarget = child;
        // Use the present on the child; after a timeout, talk to them instead (the wiki: talk, then pick it).
        boolean sent = timeoutsOf(what) % 2 == 0
            ? api.inventory.useOnNpc(presentId, n)
            : api.npcs.interact(n, "Talk-to");
        if (sent) {
            gives.merge(child.npc, 1, Integer::sum);
            main.info("{} ({}) -> {} ({}) at {}", child.present, presentId, child.npc, n.getId(), n.getWorldLocation());
            pending(what, 8, () -> {
                if (itemId(child.present) < 0) {
                    if (delivered.add(child.npc)) save();
                    return true;
                }
                return dialogueOpen();
            });
        }
    }

    // ── Minions ──────────────────────────────────────────────────────────────

    /** A dusted minion that vanished from the scene is done. */
    private void trackDust() {
        if (dustTarget == null) return;
        if (pendingDone == null || !("Dust " + dustTarget.npc).equals(pendingWhat)) { dustTarget = null; return; }
        if (!api.npcs.search().withName(dustTarget.npc).first().isPresent()) {
            if (minionsDone.add(dustTarget.npc)) {
                main.info("{} gone after the dust", dustTarget.npc);
                save();
            }
            dustTarget = null;
            clearPending();
        }
    }

    private void dustMinions() {
        int dust = itemId(ChristmasData.MAGIC_DUST);
        WorldPoint me = api.player.getWorldLocation();
        // The nearest minion in view that isn't done; else walk to the next one's spot.
        NPC best = null;
        ChristmasData.Minion bestM = null;
        int bestD = Integer.MAX_VALUE;
        ChristmasData.Minion firstLeft = null;
        for (ChristmasData.Minion m : ChristmasData.Minion.values()) {
            if (minionsDone.contains(m.npc)) continue;
            if (firstLeft == null) firstLeft = m;
            Optional<NPC> n = api.npcs.search().withName(m.npc).nearestReachable();
            if (!n.isPresent()) continue;
            int d = me == null ? 0 : me.distanceTo(n.get().getWorldLocation());
            if (d < bestD) { bestD = d; best = n.get(); bestM = m; }
        }
        if (firstLeft == null) { step = "Minions done"; return; }
        if (best == null) {
            step = "Looking for the " + firstLeft.npc;
            if (near(firstLeft.tile, 3)) {
                int looked = minionLookTicks.merge(firstLeft, 1, Integer::sum);
                if (looked > 10) stuck(firstLeft.npc + " not found near " + firstLeft.tile + " (done: " + minionsDone + ")");
                return;
            }
            walk(firstLeft.tile);
            return;
        }
        final ChristmasData.Minion m = bestM;
        seen("npc", m.npc, best.getId(), best.getWorldLocation());
        step = "Magic dust on the " + m.npc;
        final String what = "Dust " + m.npc;
        // The dust only works once Anti-Santa has explained it: ask him after two dusts without effect.
        if (timeoutsOf(what) >= 2 && !dustTalked) {
            main.info("The dust did nothing twice: asking Anti-Santa first");
            talkAnti(Phase.DUST, "where are the minions", ChristmasData.SQUARE);
            if (pendingWhat != null && pendingWhat.startsWith("Talk-to")) { dustTalked = true; save(); }
            return;
        }
        if (timeoutsOf(what) >= 5) { stuck("The magic dust has no effect on the " + m.npc); return; }
        if (!Reachability.canReach(best)) { walk(best.getWorldLocation()); return; }
        if (!main.cursor(W_ACTION)) return;
        if (api.inventory.useOnNpc(dust, best)) {
            dustTarget = m;
            main.info("Magic dust ({}) -> {} ({}) at {}", dust, m.npc, best.getId(), best.getWorldLocation());
            pending(what, 8, () -> dialogueOpen() || minionsDone.contains(m.npc));
        }
    }

    // ── Problems ─────────────────────────────────────────────────────────────

    private boolean needSlots(int n) {
        if (api.inventory.emptySlots() >= n) return false;
        fail("Need " + n + " free inventory slot(s) for the next Christmas event item");
        return true;
    }

    /** Something the script doesn't know how to get past: tell the bridge, then stop. */
    private void stuck(String why) {
        main.incident("christmas_stuck", "Christmas " + cachedPhase.name() + ": " + why);
        fail(why);
    }

    // ── Inventory ────────────────────────────────────────────────────────────

    private int itemId(String name) {
        ItemContainer c = client.getItemContainer(InventoryID.INV);
        if (c == null) return -1;
        for (Item i : c.getItems()) {
            if (i == null || i.getId() <= 0) continue;
            if (itemName(i.getId()).equalsIgnoreCase(name)) return i.getId();
        }
        return -1;
    }

    private boolean holds(String name) { return itemId(name) >= 0; }

    /** Varbit 17000 (seen live: 5 started, 10 decorations done, 15 letter received) sets the flags it proves. */
    private void syncFromVarbit() {
        int v = client.getVarbitValue(ChristmasData.VARBIT_PROGRESS);
        int hash = flagsHash();
        if (v >= ChristmasData.STAGE_STARTED) started = true;
        if (v >= ChristmasData.STAGE_DECORATED) decorationsDone = true;
        if (flagsHash() != hash) {
            main.info("Progress varbit {} = {}: flags now {}", ChristmasData.VARBIT_PROGRESS, v, flags());
            save();
        }
    }

    private int presentsHeld() {
        int n = 0;
        for (ChristmasData.Child c : ChristmasData.Child.values()) if (holds(c.present)) n++;
        return n;
    }

    // ── Objects and interfaces ───────────────────────────────────────────────

    private ObjectComposition composition(int id) {
        try {
            ObjectComposition c = client.getObjectDefinition(id);
            if (c != null && c.getImpostorIds() != null) {
                ObjectComposition imp = c.getImpostor();
                if (imp != null) return imp;
            }
            return c;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String signature(ObjectComposition c) {
        if (c == null) return "gone";
        StringBuilder sb = new StringBuilder(String.valueOf(c.getName()));
        String[] a = c.getActions();
        if (a != null) for (String s : a) if (s != null) sb.append('|').append(s);
        return sb.toString();
    }

    /** The object with that id at the tile, as name and actions ("gone" when it's not there). */
    private String signatureAt(WorldPoint tile, int id) {
        for (TileObject o : api.objects.searchAll().atLocation(tile).list()) {
            if (o.getId() == id) return signature(composition(id));
        }
        return "gone";
    }

    /** The tile still holds objects, none of them a decoration box: it was set up (an empty lookup proves nothing). */
    private boolean boxSetUpAt(WorldPoint tile) {
        List<TileObject> here = api.objects.searchAll().atLocation(tile).list();
        if (here.isEmpty()) return false;
        for (TileObject o : here) {
            ObjectComposition c = composition(o.getId());
            if (c != null && isDecorationBox(c)) return false;
        }
        return true;
    }

    /** Visible interface groups (root widget shown). */
    private Set<Integer> visibleGroups() {
        Set<Integer> s = new TreeSet<>();
        for (int g = 0; g < 1000; g++) {
            Widget w = client.getWidget(g, 0);
            if (w != null && !w.isHidden()) s.add(g);
        }
        return s;
    }

    /** Interfaces open now that weren't just before the last Box of presents click, dialogues left out. */
    private Set<Integer> newInterfaces() {
        if (boxBaseline == null) return new TreeSet<>();
        Set<Integer> s = visibleGroups();
        s.removeAll(boxBaseline);
        for (int g : DIALOGUE_GROUPS) s.remove(g);
        s.remove(162);   // chatbox
        return s;
    }

    private void seen(String kind, String name, int id, WorldPoint tile) {
        String key = kind + " " + name + " id=" + id;
        if (idsSeen.add(key)) main.info("Seen {} at {}", key, tile);
    }

    // ── Saved flags ──────────────────────────────────────────────────────────

    private int flagsHash() { return flags().hashCode(); }

    private String flags() {
        return "started=" + started + " decorations=" + decorationsDone + " presentsTaken=" + presentsTaken
            + " delivered=" + delivered + " minionsCalled=" + minionsCalled + " dustTalked=" + dustTalked
            + " minionsDone=" + minionsDone + " minionsGone=" + minionsGone + " complete=" + completeSeen;
    }

    private boolean load() {
        Player p = client.getLocalPlayer();
        String name = p == null ? null : p.getName();
        if (name == null || name.isEmpty()) return false;
        loaded = true;
        try {
            Path dir = Paths.get(System.getProperty("user.home"), ".runelite", "holidayevents");
            Files.createDirectories(dir);
            saveFile = dir.resolve("christmas2026-" + name.replaceAll("[^A-Za-z0-9_-]", "_") + ".properties");
            if (Files.isRegularFile(saveFile)) {
                Properties pr = new Properties();
                try (InputStream in = Files.newInputStream(saveFile)) { pr.load(in); }
                started = bool(pr, "started");
                decorationsDone = bool(pr, "decorationsDone");
                presentsTaken = bool(pr, "presentsTaken");
                minionsCalled = bool(pr, "minionsCalled");
                dustTalked = bool(pr, "dustTalked");
                minionsGone = bool(pr, "minionsGone");
                completeSeen = bool(pr, "complete");
                list(pr, "delivered", delivered);
                list(pr, "minionsDone", minionsDone);
                main.info("Christmas progress loaded from {}: {}", saveFile, flags());
            } else {
                main.info("No saved Christmas progress for {}: starting fresh", name);
            }
            if (resetOnLoad) resetSaved();
        } catch (Throwable t) {
            main.info("Christmas progress can't be loaded or saved (mark the script Trusted): {}", t.toString());
            saveFile = null;
        }
        return true;
    }

    private void save() {
        if (saveFile == null) return;
        Properties pr = new Properties();
        pr.setProperty("started", String.valueOf(started));
        pr.setProperty("decorationsDone", String.valueOf(decorationsDone));
        pr.setProperty("presentsTaken", String.valueOf(presentsTaken));
        pr.setProperty("minionsCalled", String.valueOf(minionsCalled));
        pr.setProperty("dustTalked", String.valueOf(dustTalked));
        pr.setProperty("minionsGone", String.valueOf(minionsGone));
        pr.setProperty("complete", String.valueOf(completeSeen));
        pr.setProperty("delivered", String.join(",", delivered));
        pr.setProperty("minionsDone", String.join(",", minionsDone));
        try (OutputStream out = Files.newOutputStream(saveFile)) {
            pr.store(out, "Holiday Events: Christmas 2026 progress");
        } catch (Throwable t) {
            main.info("Saving Christmas progress failed: {}", t.toString());
        }
    }

    /** Forgets the saved flags (the "Reset saved progress" setting). */
    private void resetSaved() {
        started = decorationsDone = presentsTaken = minionsCalled = dustTalked = minionsGone = completeSeen = false;
        delivered.clear();
        minionsDone.clear();
        save();
        main.info("Christmas progress reset");
    }

    private static boolean bool(Properties p, String k) { return Boolean.parseBoolean(p.getProperty(k, "false")); }

    private static void list(Properties p, String k, Set<String> into) {
        String v = p.getProperty(k, "");
        for (String s : v.split(",")) if (!s.trim().isEmpty()) into.add(s.trim());
    }

    // ── Bridge ───────────────────────────────────────────────────────────────

    @Override
    public Map<String, Object> debugState() {
        Map<String, Object> m = super.debugState();
        m.put("phase", cachedPhase.name());
        m.put("flags", flags());
        m.put("antiTalks", new LinkedHashMap<>(antiTalks));
        m.put("triedBoxes", triedBoxes.toString());
        m.put("boxClicks", boxClicks);
        m.put("codeTries", codeTries);
        m.put("idsSeen", new ArrayList<>(idsSeen));
        m.put("varbitLog", new ArrayList<>(varbitLog));
        m.put("newInterfaces", newInterfaces().toString());
        m.put("progressVarbit", client.getVarbitValue(ChristmasData.VARBIT_PROGRESS));
        if (CombinationLock.open(client)) m.put("lockTree", lock.tree());
        if (cachedPhase == Phase.DECORATE) m.put("decorScan", decorScan());
        return m;
    }
}
