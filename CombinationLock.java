import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;

import net.runelite.api.Client;
import net.runelite.api.MenuAction;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.util.Text;
import org.pureapps.api.Api;

/**
 * Solves the dial combination lock (interface 809, InterfaceID.COMBINATION_LOCK) one click per
 * call. Layout seen live (2026-12-23, Box of presents): 809.4 holds five dials left to right; each
 * dial shows three letters in a column (the one above, the current one in the middle, the one
 * below) and has a "Turn Dial" arrow above and below. A dial's letters are its own set, not A-Z
 * (e.g. O / L / I), so the solver reads the letters rather than counting steps: it learns which
 * arrow brings the upper letter into the middle, turns straight to the target when it shows above
 * or below, and otherwise keeps turning one way until it comes round. Then it presses Confirm.
 *
 * Returns a problem text (and logs the lock's widget tree) when the layout can't be read.
 */
final class CombinationLock {

    static final int GROUP = 809;
    private static final int MAX_TURNS_PER_DIAL = 40;

    private final Main main;
    private final Api api;
    private final Client client;

    private int lastClickTick = -100;
    private int confirmTicks = -100;
    private int lastSeenTick = -100;
    private int confirms = 0;
    private int badReads = 0;
    private int[] turns = new int[0];
    /** True when the top arrow brings the upper letter into the middle; null until seen. */
    private Boolean topBringsUpper;
    // The last turn, to learn from: dial, arrow, letters before.
    private int lastDial = -1;
    private boolean lastTop;
    private char lastUpper, lastMid, lastLower;
    private boolean treeLogged;

    /** One dial: its letters and arrows. */
    private static final class Dial {
        int x;
        char upper = '?', mid = '?', lower = '?';
        Widget top, bottom;
    }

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
            // Opened afresh (or after a wrong code): forget the last turn, keep what the arrows do.
            lastDial = -1; confirmTicks = -100; confirms = 0; badReads = 0; turns = new int[code.length()];
        }
        lastSeenTick = tick;
        if (tick - lastClickTick < 2) return null;   // let the last click show

        List<Widget> all = collect();
        List<Dial> dials = dials(all);
        if (dials.size() != code.length() || !complete(dials)) {
            // The letters may fill in a tick late or blink while turning: only a steady misread is a problem.
            if (++badReads < 4) return null;
            logTree(all);
            return "read " + dials.size() + " dial(s) (" + describe(dials) + "), the code " + code + " needs " + code.length();
        }
        badReads = 0;
        String shown = middles(dials);

        // Learn what the last turn did; wait for it to show first (a click can land a tick or two late).
        if (lastDial >= 0) {
            Dial d = dials.get(lastDial);
            if (d.mid == lastMid && tick - lastClickTick < 6) return null;
            if (d.mid != lastMid && topBringsUpper == null) {
                boolean broughtUpper = d.mid == lastUpper;
                boolean broughtLower = d.mid == lastLower;
                if (broughtUpper != broughtLower) {
                    topBringsUpper = lastTop == broughtUpper;
                    main.info("Lock: the {} arrow brings the {} letter into the middle",
                        lastTop ? "top" : "bottom", broughtUpper ? "upper" : "lower");
                }
            }
            lastDial = -1;
        }

        for (int i = 0; i < dials.size(); i++) {
            Dial d = dials.get(i);
            char want = Character.toUpperCase(code.charAt(i));
            if (d.mid == want) continue;
            if (turns[i] >= MAX_TURNS_PER_DIAL) {
                logTree(all);
                return "dial " + (i + 1) + " turned " + turns[i] + " times without showing '" + want + "' (lock shows " + shown + ")";
            }
            boolean useTop;
            if (want == d.upper) useTop = topBringsUpper == null || topBringsUpper;
            else if (want == d.lower) useTop = topBringsUpper != null && !topBringsUpper;
            else useTop = true;   // not in view: keep turning one way until it comes round
            Widget arrow = useTop ? (d.top != null ? d.top : d.bottom) : (d.bottom != null ? d.bottom : d.top);
            if (arrow == null) { logTree(all); return "no Turn Dial arrow next to dial " + (i + 1); }
            if (!main.cursor(8)) return null;
            boolean sent = click(arrow);
            turns[i]++;
            main.info("Lock {} -> {}: dial {} {}/{}/{} -> '{}' via {} arrow ({})", shown, code, i + 1,
                d.upper, d.mid, d.lower, want, arrow == d.top ? "top" : "bottom", sent ? "clicked" : "NOT sent");
            lastDial = i;
            lastTop = arrow == d.top;
            lastUpper = d.upper;
            lastMid = d.mid;
            lastLower = d.lower;
            lastClickTick = tick;
            return null;
        }

        // Every dial shows the code: confirm (again after 6 ticks if the lock stays open).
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

    /** The dials, left to right: single-letter texts grouped into columns, with their Turn Dial arrows. */
    private static List<Dial> dials(List<Widget> all) {
        List<Widget> letters = new ArrayList<>();
        List<Widget> arrows = new ArrayList<>();
        for (Widget w : all) {
            String t = Text.removeTags(w.getText() == null ? "" : w.getText()).trim();
            if (t.length() == 1 && Character.isLetter(t.charAt(0))) letters.add(w);
            else if (hasAction(w, "Turn Dial")) arrows.add(w);
        }
        List<List<Widget>> cols = new ArrayList<>();
        letters.sort((a, b) -> Integer.compare(cx(a), cx(b)));
        for (Widget w : letters) {
            List<Widget> last = cols.isEmpty() ? null : cols.get(cols.size() - 1);
            if (last != null && Math.abs(cx(last.get(0)) - cx(w)) <= 12) last.add(w);
            else { List<Widget> c = new ArrayList<>(); c.add(w); cols.add(c); }
        }
        List<Dial> out = new ArrayList<>();
        for (List<Widget> c : cols) {
            c.sort((a, b) -> Integer.compare(cy(a), cy(b)));
            Dial d = new Dial();
            d.x = cx(c.get(0));
            if (c.size() == 3) {
                d.upper = letter(c.get(0)); d.mid = letter(c.get(1)); d.lower = letter(c.get(2));
            } else if (c.size() == 1) {
                d.mid = letter(c.get(0));
            } else {
                d.mid = '?';   // unexpected: reported by complete()
            }
            int midY = cy(c.get(c.size() / 2));
            for (Widget a : arrows) {
                if (Math.abs(cx(a) - d.x) > 20) continue;
                if (cy(a) < midY) { if (d.top == null || cy(a) > cy(d.top)) d.top = a; }
                else if (d.bottom == null || cy(a) < cy(d.bottom)) d.bottom = a;
            }
            out.add(d);
        }
        return out;
    }

    private static boolean complete(List<Dial> dials) {
        for (Dial d : dials) if (d.mid == '?' || (d.top == null && d.bottom == null)) return false;
        return true;
    }

    private static String middles(List<Dial> dials) {
        StringBuilder sb = new StringBuilder();
        for (Dial d : dials) sb.append(d.mid);
        return sb.toString();
    }

    private static String describe(List<Dial> dials) {
        List<String> l = new ArrayList<>();
        for (Dial d : dials) l.add(d.upper + "/" + d.mid + "/" + d.lower + (d.top == null ? "" : "^") + (d.bottom == null ? "" : "v"));
        return l.toString();
    }

    private static int cx(Widget w) { Rectangle r = w.getBounds(); return r.x + r.width / 2; }
    private static int cy(Widget w) { Rectangle r = w.getBounds(); return r.y + r.height / 2; }

    private static char letter(Widget w) {
        String t = Text.removeTags(w.getText() == null ? "" : w.getText()).trim();
        return t.isEmpty() ? '?' : Character.toUpperCase(t.charAt(0));
    }

    private static boolean hasAction(Widget w, String action) {
        String[] a = w.getActions();
        if (a == null) return false;
        for (String s : a) if (s != null && s.equalsIgnoreCase(action)) return true;
        return false;
    }

    /**
     * Clicks through the client's own menu path, like a mouse click. The dials turn in a client
     * script that runs on the menu click: PureApi's widget interact sends the same CC_OP straight
     * to the server (WIDGET_OPTION [809.4, 4, -1, 1]), which the game ignores, while a hand click
     * logged as CC_OP id=1 param0=4 param1=53018628 turns the dial (seen live 2026-12-23).
     */
    private boolean click(Widget w) {
        String[] a = w.getActions();
        if (a == null) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i] == null || a[i].isEmpty()) continue;
            client.menuAction(w.getIndex(), w.getId(), MenuAction.CC_OP, i + 1, w.getItemId(), a[i], "");
            return true;
        }
        return false;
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
