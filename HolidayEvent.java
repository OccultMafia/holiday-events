/** Every holiday event the script can play: the drop-down at the top of the settings. */
public enum HolidayEvent {
    CHRISTMAS_2026("Christmas 2026 - A Change of Claus"),
    HALLOWEEN_2026("Halloween 2026 - All trick, no treats");

    private final String label;

    HolidayEvent(String label) { this.label = label; }

    @Override
    public String toString() { return label; }
}
