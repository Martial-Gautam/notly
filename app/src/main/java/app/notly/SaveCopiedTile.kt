package app.notly

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService

/** "Save copied" Quick Settings tile: opens the share receiver, which reads the clipboard once it has focus. */
class SaveCopiedTile : TileService() {
    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        val intent = Intent(this, ShareReceiverActivity::class.java)
            .setAction(ShareReceiverActivity.ACTION_SAVE_CLIPBOARD)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val go = {
            // API 34+ throws on the Intent overload; it needs a PendingIntent.
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            else @Suppress("DEPRECATION") startActivityAndCollapse(intent)
        }
        if (isLocked) unlockAndRun(go) else go()
    }
}
