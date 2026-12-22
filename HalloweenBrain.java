import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import net.runelite.api.Client;
import net.runelite.api.GameObject;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStats;
import org.pureapps.api.Api;
import org.pureapps.api.util.Reachability;

/**
 * The 2026 Halloween event ("All trick, no treats") as a stage machine keyed on varbit 16579.
 * Looks at the game, does at most one click, returns. Every click first asks Main.cursor(weight)
 * (always true when running solo).
 */
public final class HalloweenBrain extends HolidayBrain {

    private final HolidayEventsConfig config;
    private final ItemManager itemManager;

    private int lastStage = -1;
    private int stageSinceTick = 0;

    // Costume
    private int piecesNeeded;
    private int storeVisits = 0;
    private final Set<Integer> takenFromStore = new HashSet<>();
    private final Set<Integer> notWearable = new HashSet<>();
    private int closeTries = 0;

    // Misc
    private int riddleAttempt = 0;
    private int roamIdx = 0;
    private boolean rewardClosed = false;

    public HalloweenBrain(Main main, Api api, Client client, HolidayEventsConfig config, ItemManager itemManager) {
        super(main, api, client);
        this.config = config;
        this.itemManager = itemManager;
        this.piecesNeeded = Math.max(1, Math.min(8, config.costumePieces()));
    }

    @Override public String eventName() { return "Halloween 2026"; }
    @Override public int stage() { return client.getVarbitValue(HalloweenData.VARBIT_PROGRESS); }
    @Override public String stageText() { return stage() + " / 45"; }
    @Override public String completeMessage() { return "Halloween event complete (varbit 16579 = 45)"; }

    @Override
    public String progress() {
        switch (stage()) {
            case HalloweenData.STAGE_SMASH: return "lanterns " + countDone(lanternVarbits()) + "/8";
            case HalloweenData.STAGE_SPOOK: return "costume " + wornPieces() + "/" + piecesNeeded
                + ", children " + countDone(HalloweenData.CHILD_VARBITS) + "/5";
            case HalloweenData.STAGE_ADULTS: return "adults " + countDone(HalloweenData.ADULT_VARBITS) + "/5";
            default: return "";
        }
    }

    // ── Events ───────────────────────────────────────────────────────────────

    @Override
    public void onChat(String text) {
        if (text == null) return;
        if (text.contains(HalloweenData.NOT_SCARY)) {
            int worn = wornPieces();
            piecesNeeded = Math.min(8, Math.max(piecesNeeded, worn + 1));
            main.info("Child wasn't scared (worn={}): now wearing at least {} pieces", worn, piecesNeeded);
            clearPending();
        } else if (text.contains(HalloweenData.RIDDLE_WRONG)) {
            riddleAttempt++;
            main.info("Riddle answer rejected (attempt {})", riddleAttempt);
        }
    }

    @Override
    protected String[] optionPreferences() { return HalloweenData.CHEMIST_OPTIONS; }

    @Override
    protected void answerInput() {
        if (riddleAttempt > 1) { fail("Riddle answers " + config.riddleAnswer() + " and 105 were both rejected"); return; }
        String answer = riddleAttempt == 0 ? config.riddleAnswer().trim() : HalloweenData.FALLBACK_RIDDLE_ANSWER;
        step = "Riddle answer " + answer;
        typeInput(answer);
    }

    // ── Tick ─────────────────────────────────────────────────────────────────

    @Override
    public void tick(int tickCounter) {
        tick = tickCounter;
        int stage = stage();
        if (stage != lastStage) {
            main.info("Stage {} -> {}", lastStage, stage);
            lastStage = stage;
            stageSinceTick = tick;
            clearPending();
        }

        if (stage >= HalloweenData.STAGE_DONE && !dialogueOpen()) { finish(); return; }
        if (api.player.inCutscene()) { step = "Cutscene"; clearPending(); return; }
        if (handleDialogue()) return;
        if (waitingOnPending()) return;
        if (main.walking()) { step = "Walking: " + step.replace("Walking: ", ""); return; }

        // Diango's store left open outside the costume step (or once the costume is complete).
        if (storeOpen() && (stage != HalloweenData.STAGE_SPOOK || storePick() == null)) { closeStore(); return; }
        closeTries = 0;

        switch (stage) {
            case HalloweenData.STAGE_NOT_STARTED:
            case HalloweenData.STAGE_REPORT_LANTERNS:
            case HalloweenData.STAGE_REPORT_CHILDREN:
            case HalloweenData.STAGE_REPORT_ADULTS:
                step = "Talk to Henja/Angel";
                talkToChildren();
                return;
            case HalloweenData.STAGE_SMASH:
                smashLanterns();
                return;
            case HalloweenData.STAGE_SPOOK:
                if (wornPieces() < piecesNeeded) costume();
                else spookChildren();
                return;
            case HalloweenData.STAGE_CHEMIST:
                if (api.inventory.emptySlots() < 1) { fail("Inventory full: the Chemist needs 1 free slot for the sugar"); return; }
                step = "Chemist riddle";
                talkToChemist();
                return;
            case HalloweenData.STAGE_ADULTS:
                candyOnions();
                return;
            case HalloweenData.STAGE_REWARD:
                if (api.inventory.emptySlots() < 8) { fail("Need 8 free inventory slots for the rewards"); return; }
                step = "Claim reward";
                talkToChildren();
                return;
            default:
                step = "Waiting (stage " + stage + ")";
        }
    }

    // ── Stages ───────────────────────────────────────────────────────────────

    private void talkToChildren() {
        int first = stage() == HalloweenData.STAGE_NOT_STARTED || stage() >= HalloweenData.STAGE_REWARD
            ? HalloweenData.HENJA : HalloweenData.ANGEL;
        Optional<NPC> npc = api.npcs.search().withId(first).nearestReachable();
        if (!npc.isPresent()) npc = api.npcs.search().withId(HalloweenData.HENJA, HalloweenData.ANGEL).nearestReachable();
        talkTo(npc, HalloweenData.HOUSE);
    }

    private void talkToChemist() {
        talkTo(api.npcs.search().withId(HalloweenData.CHEMIST).nearestReachable(), HalloweenData.CHEMIST_TILE);
    }

    private void smashLanterns() {
        // The crate is by the back door: take the 5 old onions now and save a trip at stage 30.
        if (onionsHeld() < 5 && api.inventory.emptySlots() > 0) {
            step = "Take old onions";
            takeOnion();
            return;
        }
        WorldPoint me = api.player.getWorldLocation();
        HalloweenData.Lantern next = null;
        int best = Integer.MAX_VALUE;
        for (HalloweenData.Lantern l : HalloweenData.LANTERNS) {
            if (client.getVarbitValue(l.varbit) != 0) continue;
            int d = me == null ? 0 : me.distanceTo(l.tile);
            if (d < best) { best = d; next = l; }
        }
        if (next == null) { step = "Lanterns done"; return; }
        final HalloweenData.Lantern target = next;
        step = "Smash lantern at " + target.tile.getX() + "," + target.tile.getY();
        Optional<GameObject> obj = api.objects.search().atLocation(target.tile)
            .filter(o -> o.getId() == target.baseId || o.getId() == HalloweenData.LANTERN_INTACT).first();
        if (obj.isPresent() && Reachability.canReach(obj.get())) {
            if (!main.cursor(W_ACTION)) return;
            if (api.objects.interact(obj.get(), "Smash")) {
                main.info("Smash lantern {} at {}", target.baseId, target.tile);
                pending("Smash lantern", 4, () -> client.getVarbitValue(target.varbit) != 0);
            }
            return;
        }
        walk(target.tile);
    }

    private void spookChildren() {
        int[] ids = remaining(HalloweenData.CHILDREN, HalloweenData.CHILD_VARBITS);
        if (ids.length == 0) { step = "Children done"; return; }
        step = "Spook children (" + (5 - ids.length) + "/5)";
        Optional<NPC> npc = api.npcs.search().withId(ids).nearestReachable();
        if (!npc.isPresent()) { roam(); return; }
        NPC n = npc.get();
        if (!Reachability.canReach(n)) { walk(n.getWorldLocation()); return; }
        final int varbit = varbitFor(n.getId(), HalloweenData.CHILDREN, HalloweenData.CHILD_VARBITS);
        if (!main.cursor(W_ACTION)) return;
        if (api.npcs.interact(n, "Spook")) {
            main.info("Spook child {} at {}", n.getId(), n.getWorldLocation());
            pending("Spook child", 5, () -> client.getVarbitValue(varbit) != 0);
        }
    }

    private void candyOnions() {
        int[] ids = remaining(HalloweenData.ADULTS, HalloweenData.ADULT_VARBITS);
        if (ids.length == 0) { step = "Adults done"; return; }
        int candy = api.inventory.count(HalloweenData.CANDY_ONION);
        int old = api.inventory.count(HalloweenData.OLD_ONION);
        boolean molten = api.inventory.contains(HalloweenData.MOLTEN_SUGAR);

        // Coat every old onion first while standing at the range (0-tick, no walking between).
        if (molten && old > 0 && candy < ids.length) {
            step = "Dip onions (" + candy + "/" + ids.length + ")";
            if (!main.cursor(W_ACTION)) return;
            final int before = candy;
            if (api.inventory.useOnItem(HalloweenData.MOLTEN_SUGAR, HalloweenData.OLD_ONION)) {
                pending("Dip onion", 2, () -> api.inventory.count(HalloweenData.CANDY_ONION) > before);
            }
            return;
        }
        if (candy > 0 && (candy >= ids.length || old == 0)) {
            step = "Give candy onions (" + (5 - ids.length) + "/5)";
            Optional<NPC> npc = api.npcs.search().withId(ids).nearestReachable();
            if (!npc.isPresent()) { roam(); return; }
            NPC n = npc.get();
            if (!Reachability.canReach(n)) { walk(n.getWorldLocation()); return; }
            final int varbit = varbitFor(n.getId(), HalloweenData.ADULTS, HalloweenData.ADULT_VARBITS);
            if (!main.cursor(W_ACTION)) return;
            if (api.inventory.useOnNpc(HalloweenData.CANDY_ONION, n)) {
                main.info("Candy onion -> adult {} at {}", n.getId(), n.getWorldLocation());
                // The adult answers with a dialogue line (handled), then eats it and the varbit flips.
                pending("Give candy onion", 8, () -> client.getVarbitValue(varbit) != 0);
            }
            return;
        }
        if (candy + old < ids.length) {
            if (api.inventory.emptySlots() == 0) { fail("Inventory full: can't take more old onions"); return; }
            step = "Take old onions";
            takeOnion();
            return;
        }
        if (!molten) {
            if (!api.inventory.contains(HalloweenData.SUGAR)) {
                // The sugar arrives a tick after the riddle dialogue: only go back once it's really gone.
                if (tick - stageSinceTick < 5) { step = "Waiting for the sugar"; return; }
                step = "Sugar lost: back to the Chemist";
                talkToChemist();
                return;
            }
            step = "Melt sugar on the range";
            Optional<GameObject> range = api.objects.search().withId(HalloweenData.RANGE).nearestReachable();
            if (range.isPresent() && Reachability.canReach(range.get())) {
                if (!main.cursor(W_ACTION)) return;
                if (api.inventory.useOnObject(HalloweenData.SUGAR, range.get())) {
                    main.info("Sugar -> range at {}", range.get().getWorldLocation());
                    pending("Melt sugar", 6, () -> api.inventory.contains(HalloweenData.MOLTEN_SUGAR));
                }
                return;
            }
            walk(HalloweenData.RANGE_TILE);
        }
    }

    private int onionsHeld() {
        return api.inventory.count(HalloweenData.OLD_ONION) + api.inventory.count(HalloweenData.CANDY_ONION);
    }

    private void takeOnion() {
        Optional<GameObject> crate = api.objects.search().withId(HalloweenData.CRATE_OF_ONIONS).nearestReachable();
        if (crate.isPresent() && Reachability.canReach(crate.get())) {
            if (!main.cursor(W_ACTION)) return;
            final int before = api.inventory.count(HalloweenData.OLD_ONION);
            if (api.objects.interact(crate.get(), "Take-from")) {
                pending("Take onion", 4, () -> api.inventory.count(HalloweenData.OLD_ONION) > before);
            }
            return;
        }
        walk(HalloweenData.CRATE_TILE);
    }

    // ── Costume (Diango's Holiday-items) ─────────────────────────────────────

    private void costume() {
        // 1. Wear a Halloween piece from the inventory whose slot has no Halloween piece yet.
        Item wear = wearableForFreeSlot();
        if (wear != null) {
            if (storeOpen()) { closeStore(); return; }
            final int id = wear.getId();
            step = "Wear " + itemName(id);
            if (!main.cursor(W_ACTION)) return;
            if (api.inventory.equip(id)) {
                main.info("Wear {} (slot {}, {}/{} pieces)", itemName(id), slotOf(id), wornPieces() + 1, piecesNeeded);
                pending("Wear " + itemName(id), 3, () -> isWorn(id));
            } else {
                notWearable.add(id);
            }
            return;
        }
        // 2. Store open: take pieces for slots nothing covers yet.
        if (storeOpen()) {
            Widget pick = storePick();
            if (pick == null) { closeStore(); return; }
            final int id = pick.getItemId();
            step = "Take " + itemName(id);
            if (!main.cursor(W_ACTION)) return;
            if (api.widgets.interact(pick, "Take")) {
                takenFromStore.add(id);
                main.info("Diango: take {} (slot {})", itemName(id), slotOf(id));
                pending("Take " + itemName(id), 3, () -> api.inventory.contains(id));
            }
            return;
        }
        if (storeVisits >= 3) {
            fail("Diango has no more Halloween pieces for free slots: wear " + piecesNeeded + " pieces by hand");
            return;
        }
        // 3. Go to Diango.
        step = "Costume from Diango";
        Optional<NPC> diango = api.npcs.search().withId(HalloweenData.DIANGO).nearestReachable();
        if (diango.isPresent() && Reachability.canReach(diango.get())
                && diango.get().getWorldLocation().distanceTo(HalloweenData.DIANGO_TILE) < 15) {
            if (!main.cursor(W_ACTION)) return;
            if (api.npcs.interact(diango.get(), "Holiday-items")) {
                storeVisits++;
                main.info("Diango: Holiday-items (visit {})", storeVisits);
                pending("Open Diango's store", 6, this::storeOpen);
            }
            return;
        }
        walk(HalloweenData.DIANGO_TILE);
    }

    /**
     * Next store item to take: one per free equipment slot, the chosen set first, then the other
     * sets, until worn + carried pieces cover piecesNeeded slots. Null when nothing more is needed.
     */
    private Widget storePick() {
        Set<Integer> covered = coveredSlots();
        if (covered.size() >= piecesNeeded) return null;
        List<Widget> items = api.widgets.query().group(HalloweenData.DIANGO_STORE_GROUP).list();
        CostumeSet preferred = config.costumeSet();
        Widget pick = pickFrom(items, covered, preferred);
        if (pick != null) return pick;
        for (CostumeSet s : CostumeSet.values()) {
            if (s == preferred) continue;
            pick = pickFrom(items, covered, s);
            if (pick != null) return pick;
        }
        return null;
    }

    private Widget pickFrom(List<Widget> items, Set<Integer> covered, CostumeSet set) {
        for (Widget w : items) {
            int id = w.getItemId();
            if (id <= 0 || takenFromStore.contains(id) || w.isHidden()) continue;
            if (!set.matches(itemName(id))) continue;
            int slot = slotOf(id);
            if (slot < 0 || covered.contains(slot)) continue;
            return w;
        }
        return null;
    }

    /** Equipment slots covered by a Halloween piece, worn or carried. */
    private Set<Integer> coveredSlots() {
        Set<Integer> s = new HashSet<>();
        for (int id : halloweenIds(InventoryID.WORN)) s.add(slotOf(id));
        for (int id : halloweenIds(InventoryID.INV)) s.add(slotOf(id));
        s.remove(-1);
        return s;
    }

    private Item wearableForFreeSlot() {
        Set<Integer> wornSlots = new HashSet<>();
        for (int id : halloweenIds(InventoryID.WORN)) wornSlots.add(slotOf(id));
        ItemContainer c = client.getItemContainer(InventoryID.INV);
        if (c == null) return null;
        for (Item i : c.getItems()) {
            if (i == null || i.getId() <= 0 || notWearable.contains(i.getId())) continue;
            if (!CostumeSet.isHalloweenWearable(itemName(i.getId()))) continue;
            int slot = slotOf(i.getId());
            if (slot < 0 || wornSlots.contains(slot)) continue;
            return i;
        }
        return null;
    }

    private List<Integer> halloweenIds(int containerId) {
        List<Integer> out = new java.util.ArrayList<>();
        ItemContainer c = client.getItemContainer(containerId);
        if (c == null) return out;
        for (Item i : c.getItems()) {
            if (i == null || i.getId() <= 0 || notWearable.contains(i.getId())) continue;
            if (CostumeSet.isHalloweenWearable(itemName(i.getId()))) out.add(i.getId());
        }
        return out;
    }

    private int wornPieces() {
        Set<Integer> s = new HashSet<>();
        for (int id : halloweenIds(InventoryID.WORN)) s.add(slotOf(id));
        return s.size();
    }

    private boolean isWorn(int id) {
        return halloweenIds(InventoryID.WORN).contains(id);
    }

    /** Equipment slot index of an item, or -1 when it can't be worn. */
    private int slotOf(int id) {
        try {
            ItemStats st = itemManager.getItemStats(id);
            if (st == null || !st.isEquipable() || st.getEquipment() == null) return -1;
            return st.getEquipment().getSlot();
        } catch (Throwable t) {
            return -1;
        }
    }

    private boolean storeOpen() {
        Widget w = client.getWidget(HalloweenData.DIANGO_STORE_GROUP, 0);
        return w != null && !w.isHidden();
    }

    /** Closes Diango's store with its own Close button (78.2), the way a player clicks the X. */
    private void closeStore() {
        step = "Close Diango's store";
        if (pendingDone != null) return;
        if (!main.cursor(W_ACTION)) return;
        closeTries++;
        Widget close = client.getWidget(HalloweenData.DIANGO_STORE_GROUP, HalloweenData.DIANGO_STORE_CLOSE_CHILD);
        boolean sent = false;
        if (close != null && !close.isHidden()) {
            sent = api.widgets.interact(close, "Close");
            if (!sent && close.getChildren() != null) {
                for (Widget ch : close.getChildren()) {
                    if (ch != null && hasAction(ch, "Close")) { sent = api.widgets.interact(ch, "Close"); break; }
                }
            }
        }
        if (!sent) {
            List<Widget> any = api.widgets.query().group(HalloweenData.DIANGO_STORE_GROUP).visible().hasAction("Close").list();
            if (!any.isEmpty()) sent = api.widgets.interact(any.get(0), "Close");
        }
        main.info("Diango store: Close {} (try {})", sent ? "clicked" : "NOT found", closeTries);
        if (!sent && closeTries >= 3) {
            // Last resort: walking away closes any interface.
            WorldPoint me = api.player.getWorldLocation();
            if (me != null) api.movement.walk(new WorldPoint(me.getX(), me.getY() - 2, me.getPlane()));
        }
        pending("Close Diango's store", 3, () -> !storeOpen());
    }

    // ── Finish ───────────────────────────────────────────────────────────────

    private void finish() {
        step = "Complete";
        if (!rewardClosed) {
            rewardClosed = true;
            Widget close = client.getWidget(HalloweenData.REWARD_GROUP, HalloweenData.REWARD_CLOSE_CHILD);
            if (close != null && !close.isHidden() && main.cursor(W_ACTION)) {
                api.widgets.interact(close, "Close");
                return;
            }
        }
        main.complete();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private void roam() {
        WorldPoint me = api.player.getWorldLocation();
        WorldPoint p = HalloweenData.ROAM[roamIdx % HalloweenData.ROAM.length];
        if (me != null && me.distanceTo(p) <= 2) {
            roamIdx++;
            p = HalloweenData.ROAM[roamIdx % HalloweenData.ROAM.length];
        }
        step = step + " - looking around";
        walk(p);
    }

    private int[] remaining(int[] ids, int[] varbits) {
        int n = 0;
        int[] out = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            if (client.getVarbitValue(varbits[i]) == 0) out[n++] = ids[i];
        }
        return java.util.Arrays.copyOf(out, n);
    }

    private static int varbitFor(int npcId, int[] ids, int[] varbits) {
        for (int i = 0; i < ids.length; i++) if (ids[i] == npcId) return varbits[i];
        return varbits[0];
    }

    private int countDone(int[] varbits) {
        int n = 0;
        for (int v : varbits) if (client.getVarbitValue(v) != 0) n++;
        return n;
    }

    private static int[] lanternVarbits() {
        int[] v = new int[HalloweenData.LANTERNS.length];
        for (int i = 0; i < v.length; i++) v[i] = HalloweenData.LANTERNS[i].varbit;
        return v;
    }
}
