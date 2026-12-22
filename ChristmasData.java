import java.util.regex.Pattern;

import net.runelite.api.coords.WorldPoint;

/**
 * The 2026 Christmas event ("A Change of Claus", Varrock, 16 Dec 2026 - 13 Jan 2027), from the
 * OSRS wiki page and its transcript (2026-12-23).
 *
 * The wiki gives no NPC, object or item ids and no progress varbit, so everything is found by
 * name and the tiles below are fallbacks to walk to when a thing isn't in the loaded scene. The
 * brain logs every id it finds and every varbit that changes: pin them here once a run has shown
 * them (see the Scripter output or the Claude Bridge incidents).
 */
public final class ChristmasData {
    private ChristmasData() {}

    // ── Progress (varbit 17000, seen live 2026-12-23) ───────────────────────
    public static final int VARBIT_PROGRESS = 17000;
    public static final int STAGE_STARTED = 5;      // talked to Anti-Santa, boxes to open
    public static final int STAGE_DECORATED = 10;   // all boxes opened, letter next
    public static final int STAGE_LETTER = 15;      // letter received, Box of presents next

    // ── NPCs ─────────────────────────────────────────────────────────────────
    public static final String ANTI_SANTA = "Anti-Santa";

    public enum Child {
        // Present colours from the tags: "To a boy in the east/south/girl in the south-west of Varrock."
        ROLAND("Roland", "Blue christmas present", 3261, 3400),
        FELIX("Felix", "Red christmas present", 3220, 3386),
        MADELINE("Madeline", "Yellow christmas present", 3187, 3407);

        public final String npc;
        public final String present;
        public final WorldPoint tile;   // the wiki's map pin

        Child(String npc, String present, int x, int y) {
            this.npc = npc;
            this.present = present;
            this.tile = new WorldPoint(x, y, 0);
        }
    }

    public enum Minion {
        ICEFIEND("Icefiend", 3212, 3428, "no, no, no"),           // next to Anti-Santa in the square
        SPIDER("Spider Minion", 3248, 3401, "teleport me away"),   // west of Aubury's Rune Shop
        CRAB("Crab Minion", 3211, 3410, "wheeee");                // south road, south of Thessalia's

        public final String npc;
        public final WorldPoint tile;
        public final String goneLine;   // what it says (lower case) as the dust sends it home

        Minion(String npc, int x, int y, String goneLine) {
            this.npc = npc;
            this.tile = new WorldPoint(x, y, 0);
            this.goneLine = goneLine;
        }
    }

    // ── Objects ──────────────────────────────────────────────────────────────
    public static final String BOX_OF_PRESENTS = "Box of presents";
    /**
     * The boxes are "Decoration box" multilocs with "Interact" (seen live 2026-12-23, e.g. id 63576 at
     * 3224,3416); an opened one shows as a "Festive Present" with no actions. Plain crates and boxes
     * around Varrock ("Crate", "Boxes" with Search) are not part of the event.
     */
    public static final Pattern DECORATION_NAME = Pattern.compile("(?i)decoration box(es)?");
    public static final String[] BOX_ACTIONS = {"Interact", "Open", "Search", "Decorate"};

    // ── Items ────────────────────────────────────────────────────────────────
    public static final String LETTER = "Letter from santa";
    public static final String MAGIC_DUST = "Magic dust";
    public static final String DEFAULT_CODE = "JOLLY";

    // ── Tiles ────────────────────────────────────────────────────────────────
    public static final WorldPoint SQUARE = new WorldPoint(3212, 3428, 0);
    public static final WorldPoint PALACE_GATE = new WorldPoint(3212, 3460, 0);      // Anti-Santa at the start
    public static final WorldPoint STORE_NORTH = new WorldPoint(3217, 3421, 0);      // after the first box
    public static final WorldPoint ANGELA_HOUSE = new WorldPoint(3237, 3415, 0);     // after the deliveries
    public static final WorldPoint PRESENT_BOX = new WorldPoint(3238, 3430, 0);      // east of the square
    /** The four decoration box spots the wiki describes (approximate). */
    public static final WorldPoint[] DECORATION_SPOTS = {
        new WorldPoint(3212, 3462, 0),   // outside the palace south entrance
        new WorldPoint(3217, 3421, 0),   // north of the general store
        new WorldPoint(3224, 3412, 0),   // by Toby and the three cages
        new WorldPoint(3224, 3404, 0),   // north of the Blue Moon Inn
    };
    /** Central Varrock: objects outside it are never taken for decoration boxes. */
    public static final int MIN_X = 3170, MAX_X = 3275, MIN_Y = 3375, MAX_Y = 3480;

    public static boolean inVarrock(WorldPoint p) {
        return p != null && p.getPlane() == 0 && p.getX() >= MIN_X && p.getX() <= MAX_X
            && p.getY() >= MIN_Y && p.getY() <= MAX_Y;
    }

    // ── Dialogue options (transcript player lines, in priority order) ────────
    public static final String[] OPTIONS = {
        "Varrock needs some decorating", "decorating", "get started",
        "put up all the decorations", "box of presents", "misplaced",
        "handed out all", "ask them to stop", "magic of Christmas",
        "Where should I find", "saved Christmas", "Yes",
    };

    // ── Texts (lower case, matched with contains) ────────────────────────────
    public static final String NOT_STARTED = "leave these boxes alone";
    public static final String STARTED = "get started";
    public static final String DECORATIONS_LEFT = "some on the ground for you to set up";
    public static final String DECORATIONS_DONE = "put up all the decorations";
    /** The game's own "no room" lines for the letter, presents and dust. */
    public static final String[] NO_SPACE = {
        "you do not have enough space", "you don't have enough space", "don't seem to have any space",
    };
    public static final String CODE_WRONG = "didn't seem to work";
    public static final String PRESENTS_TAKEN = "take some presents from the box";
    public static final String PRESENTS_ALL_TAKEN = "taken all of the presents";
    public static final String DELIVERED = "thank you, santa";
    public static final String DELIVERIES_DONE = "handed out all of my presents";
    public static final String MINIONS_CALLED = "sprinted off to the square";
    public static final String MINIONS_INVADE = "invade varrock";
    public static final String DUST_GIVEN = "take this magic dust";
    public static final String DUST_WHERE = "sprinkle the dust";
    public static final String MINIONS_GONE = "all running away";
    public static final String RETREAT = "retreat!";
    public static final String COMPLETE_1 = "you saved christmas";
    public static final String COMPLETE_2 = "don't expect this from me next year";
    public static final String COMPLETE_3 = "event complete";
    public static final Pattern SLOTS_NEEDED = Pattern.compile("(?i)you need (\\d+) more free inventory slots");
}
