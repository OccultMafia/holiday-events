import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.runelite.api.Client;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.util.Text;
import org.pureapps.api.Api;

/**
 * Solves the letter combination lock (interface 809, InterfaceID.COMBINATION_LOCK) one click per
 * call: finds the letter slots (single-letter texts, left to right) and the clickable arrows
 * above and below each, learns which way each arrow turns its letter, turns each slot the short
 * way round to the code, then presses Confirm.
 *
 * Returns a problem text (with the lock's widget tree logged) when the layout isn't one it can
 * read, so the brain can write an incident instead of guessing.
 */
final class CombinationLock {

    static final int GROUP = 809;

    private final Main main;
    private final Api api;
    private final Client client;

    private int lastClickTick = -100;
    private int confirmTicks = -100;
    private int clicks = 0;
    // Learned turn per arrow: "slot:up" -> +1 (A->B) or -1 (B->A).
    private final Map<String, Integer> learned = new HashMap<>();
    private String lastArrow;
    private char lastLetter;
    private int lastSlot = -1;
    private boolean treeLogged;
    private int lastSeenTick = -100;
    private int confirms = 0;
    private int badReads = 0;

    CombinationLock(Main main, Api api, Client client) {
        this.main = main;
        this.api = api;
        this.client = client;
    }

    static boolean open(Client client) {
        Widget w = client.getWidget(GROUP, 0);
        return w != null && !w.isHidden();
    }

    /** One step towards the code. Null while working; a problem description when it can't go on. */
    String tick(int tick, String code) {
        if (tick - lastSeenTick > 2) {
            // Opened afresh (or after a wrong code): forget the last click, keep what the arrows do.
            lastArrow = null; lastSlot = -1; confirmTicks = -100; clicks = 0; confirms = 0; badReads = 0;
        }
        lastSeenTick = tick;
        if (tick - lastClickTick < 2) return null;   // let the last click show
        List<Widget> all = collect();
        List<Widget> slots = new ArrayList<>();
        for (Widget w : all) {
            String t = Text.removeTags(w.getText() == null ? "" : w.getText()).trim();
            if (t.length() == 1 && Character.isLetter(t.charAt(0))) slots.add(w);
        }
        slots.sort((a, b) -> Integer.compare(a.getBounds().x, b.getBounds().x));
        if (slots.size() != code.length()) {
            // The letters may fill in a tick late, or blink while turning: only a steady miscount is a problem.
            if (++badReads < 4) return null;
            logTree(all);
            return "the lock shows " + slots.size() + " letter slot(s), the code " + code + " has " + code.length();
        }
        badReads = 0;
        // Learn what the last arrow did.
        if (lastArrow != null && lastSlot >= 0) {
            char now = letter(slots.get(lastSlot));
            // The click may land a tick or two late: wait for the letter to move before clicking again.
            if (now == lastLetter && tick - lastClickTick < 6) return null;
            int d = ((now - lastLetter) % 26 + 26) % 26;
            if (d == 1) learned.put(lastArrow, 1);
            else if (d == 25) learned.put(lastArrow, -1);
            else if (d != 0) main.info("Lock: {} moved {} -> {} (step {})", lastArrow, lastLetter, now, d);
            lastArrow = null;
        }
        StringBuilder shown = new StringBuilder();
        for (Widget s : slots) shown.append(letter(s));

        for (int i = 0; i < slots.size(); i++) {
            char cur = letter(slots.get(i));
            char want = Character.toUpperCase(code.charAt(i));
            if (cur == want) continue;
            Widget slot = slots.get(i);
            Widget up = arrow(all, slot, true);
            Widget down = arrow(all, slot, false);
            if (up == null && down == null) {
                logTree(all);
                return "no clickable arrow found next to letter slot " + (i + 1) + " ('" + cur + "')";
            }
            int forward = ((want - cur) % 26 + 26) % 26;          // steps A->B->C...
            int dir = forward <= 13 ? 1 : -1;
            String keyUp = i + ":up", keyDown = i + ":down";
            Widget pick;
            String key;
            if (learned.containsKey(keyUp) && up != null) {
                boolean upOk = learned.get(keyUp) == dir;
                pick = upOk || down == null ? up : down;
                key = pick == up ? keyUp : keyDown;
            } else if (learned.containsKey(keyDown) && down != null) {
                boolean downOk = learned.get(keyDown) == dir;
                pick = downOk || up == null ? down : up;
                key = pick == down ? keyDown : keyUp;
            } else {
                pick = up != null ? up : down;
                key = pick == up ? keyUp : keyDown;
            }
            if (!main.cursor(8)) return null;
            if (++clicks > 200) { logTree(all); return "over 200 lock clicks without reaching " + code + " (shows " + shown + ")"; }
            boolean sent = click(pick);
            main.info("Lock {} -> {}: slot {} '{}' -> '{}' via {} ({})", shown, code, i + 1, cur, want, key, sent ? "clicked" : "NOT sent");
            lastArrow = key;
            lastLetter = cur;
            lastSlot = i;
            lastClickTick = tick;
            return null;
        }
        // Every letter matches: confirm (again after 6 ticks if the lock stays open).
        if (tick - confirmTicks < 6) return null;
        if (confirms >= 3) { logTree(all); return "pressed Confirm " + confirms + " times on " + shown + " and the lock stays open (code wrong?)"; }
        Widget confirm = client.getWidget(InterfaceID.CombinationLock.CONFIRM_BUTTON);
        if (confirm == null || confirm.isHidden()) { logTree(all); return "the lock's Confirm button (809.5) isn't shown"; }
        if (!main.cursor(8)) return null;
        boolean sent = click(confirm);
        if (sent) confirms++;
        main.info("Lock shows {}: Confirm ({}, {})", shown, sent ? "clicked" : "NOT sent", confirms);
        confirmTicks = tick;
        lastClickTick = tick;
        return null;
    }

    private static char letter(Widget w) {
        String t = Text.removeTags(w.getText() == null ? "" : w.getText()).trim();
        return t.isEmpty() ? '?' : Character.toUpperCase(t.charAt(0));
    }

    /** The clickable widget straight above (up) or below the slot, nearest first. */
    private static Widget arrow(List<Widget> all, Widget slot, boolean above) {
        Rectangle s = slot.getBounds();
        int cx = s.x + s.width / 2, cy = s.y + s.height / 2;
        Widget best = null;
        int bestD = Integer.MAX_VALUE;
        for (Widget w : all) {
            if (w == slot || !clickable(w)) continue;
            Rectangle r = w.getBounds();
            int wx = r.x + r.width / 2, wy = r.y + r.height / 2;
            int dx = Math.abs(wx - cx);
            if (dx > Math.max(s.width, 20)) continue;
            if (above ? wy >= cy : wy <= cy) continue;
            int d = Math.abs(wy - cy) + 4 * dx;   // a neighbour slot's arrow is level with ours but further across
            if (d < bestD) { bestD = d; best = w; }
        }
        return best;
    }

    private static boolean clickable(Widget w) {
        if (w.getId() == InterfaceID.CombinationLock.CONFIRM_BUTTON || w.getId() == InterfaceID.CombinationLock.CLOSE_BUTTON) {
            return false;
        }
        String[] a = w.getActions();
        if (a == null) return false;
        for (String s : a) if (s != null && !s.isEmpty()) return true;
        return false;
    }

    private boolean click(Widget w) {
        String[] a = w.getActions();
        if (a != null) for (String s : a) if (s != null && !s.isEmpty()) return api.widgets.interact(w, s);
        return api.widgets.clickButton(w.getId());
    }

    /** Every shown widget of the lock, static, dynamic and nested children included. */
    private List<Widget> collect() {
        List<Widget> out = new ArrayList<>();
        for (int c = 0; c < 64; c++) add(out, client.getWidget(GROUP, c), 0);
        return out;
    }

    private static void add(List<Widget> out, Widget w, int depth) {
        if (w == null || w.isHidden() || depth > 6 || out.contains(w)) return;
        out.add(w);
        for (Widget[] kids : new Widget[][] {w.getStaticChildren(), w.getDynamicChildren(), w.getNestedChildren()}) {
            if (kids == null) continue;
            for (Widget k : kids) add(out, k, depth + 1);
        }
    }

    /** The lock's widget tree as text, for incidents. */
    List<String> tree() {
        List<String> l = new ArrayList<>();
        for (Widget w : collect()) {
            Rectangle r = w.getBounds();
            String t = Text.removeTags(w.getText() == null ? "" : w.getText());
            List<String> acts = new ArrayList<>();
            if (w.getActions() != null) for (String s : w.getActions()) if (s != null && !s.isEmpty()) acts.add(s);
            l.add((w.getId() & 0xFFFF) + "[" + w.getIndex() + "] type=" + w.getType() + " text='" + t + "' actions=" + acts
                + " sprite=" + w.getSpriteId() + " model=" + w.getModelId() + " at " + r.x + "," + r.y + " " + r.width + "x" + r.height);
            if (l.size() >= 80) break;
        }
        return l;
    }

    private void logTree(List<Widget> all) {
        if (treeLogged) return;
        treeLogged = true;
        main.info("Combination lock tree ({} widgets): {}", all.size(), tree());
    }
}
