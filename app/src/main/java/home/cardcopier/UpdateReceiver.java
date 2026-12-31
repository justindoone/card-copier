package home.cardcopier;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Android's answer after Card Copier hands it a new version to install. Not open to other apps. */
public final class UpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Updater.get(context).answer(intent);
    }
}
