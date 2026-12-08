package com.sonujangir.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

public class ApprovalActionReceiver extends BroadcastReceiver {

    public static BridgeClient bridgeClientInstance;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        String rid = intent.getStringExtra("rid");

        if (rid == null) return;

        NotificationHelper.cancelNotification(context, rid);

        BridgeClient client = (BridgeService.getInstance() != null && BridgeService.getInstance().getBridgeClient() != null)
                ? BridgeService.getInstance().getBridgeClient()
                : bridgeClientInstance;

        if (client == null || !client.isConnected()) {
            Toast.makeText(context, "Relay offline — open Bridge Remote app to retry", Toast.LENGTH_SHORT).show();
            return;
        }

        if ("ACTION_ALLOW".equals(action)) {
            client.sendDecision(rid, "allow");
            if (BridgeService.getInstance() != null) {
                BridgeService.getInstance().clearPendingApproval(rid);
            }
            Toast.makeText(context, "🟢 Allowed command " + rid, Toast.LENGTH_SHORT).show();
        } else if ("ACTION_DENY".equals(action)) {
            client.sendDecision(rid, "deny");
            if (BridgeService.getInstance() != null) {
                BridgeService.getInstance().clearPendingApproval(rid);
            }
            Toast.makeText(context, "🔴 Denied command " + rid, Toast.LENGTH_SHORT).show();
        }
    }
}
