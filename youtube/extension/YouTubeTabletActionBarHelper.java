package app.morphe.extension.youtube.patches.fullscreen;

import app.morphe.extension.shared.Logger;

/**
 * Runtime hooks allowing Morphe's "Video action bar layout" setting (including single-row
 * Minimal icons, Classic, and Classic Two-Rows) to work on tablets instead of staying locked
 * to YouTube's default two-row tablet action bar.
 *
 * When disabled, every injection point immediately returns the original value untouched.
 */
@SuppressWarnings("unused")
public final class YouTubeTabletActionBarHelper {

    private static final int FORM_FACTOR_SMALL = 1;
    private static final int FORM_FACTOR_LARGE = 2;

    private YouTubeTabletActionBarHelper() {
    }

    /**
     * Injection point in Morphe's RestoreOldVideoActionBarPatch.&lt;clinit&gt;() right after
     * Utils.isTablet(). When enabled, returns false so RestoreOldVideoActionBarPatch honors
     * the user's selected Video action bar layout on tablets instead of forcing DEFAULT.
     */
    public static boolean overrideIsTabletForActionBar(boolean isTablet) {
        try {
            if (!YouTubeAddonSettings.TABLET_ACTION_BAR_ENABLED.get()) {
                return isTablet;
            }
            Logger.printDebug(() -> "TabletActionBar overrideIsTabletForActionBar isTablet=" + isTablet + " -> false");
            return false;
        } catch (Exception ex) {
            Logger.printException(() -> "overrideIsTabletForActionBar failure", ex);
            return isTablet;
        }
    }

    /**
     * Injection point on YouTube's /get_watch and /next InnerTube request builders.
     * Switches LARGE_FORM_FACTOR (2) to SMALL_FORM_FACTOR (1) only on watch-next endpoints
     * so YouTube's server returns the single-row compactify_video_action_bar.e element
     * (supporting Minimal icons and Classic one-row) without altering tablet browse grids,
     * navigation bar, or the tablet two-column watch layout.
     */
    public static int getWatchActionBarFormFactor(int original) {
        try {
            if (!YouTubeAddonSettings.TABLET_ACTION_BAR_ENABLED.get()) {
                return original;
            }
            final int result = (original == FORM_FACTOR_LARGE) ? FORM_FACTOR_SMALL : original;
            Logger.printDebug(() -> "TabletActionBar getWatchActionBarFormFactor " + original + " -> " + result);
            return result;
        } catch (Exception ex) {
            Logger.printException(() -> "getWatchActionBarFormFactor failure", ex);
            return original;
        }
    }
}
