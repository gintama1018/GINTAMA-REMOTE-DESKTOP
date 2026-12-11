package com.sonujangir.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

/**
 * Handles ONLY fail-closed notification shade actions (Deny).
 * "Allow" is intentionally disabled from notifications and requires
 * opening the app + passing native BiometricPrompt verification.
 */
public class ApprovalActionReceiver extends BroadcastReceiver {

    public static BridgeClient bridgeClientInstance;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        String rid = intent.getStringExtra("rid");
        if (rid == null || !"ACTION_DENY".equals(action)) {
            return;
        }

        BridgeClient client = (BridgeService.getInstance() != null && BridgeService.getInstance().getBridgeClient() != null)
                ? BridgeService.getInstance().getBridgeClient()
                : bridgeClientInstance;

        if (client == null || !client.isConnected()) {
            Toast.makeText(context, "Relay offline — decision NOT sent. Open Bridge Remote.", Toast.LENGTH_SHORT).show();
            return;
        }

        boolean sent = client.sendDecision(rid, "deny");
        if (sent) {
            NotificationHelper.cancelNotification(context, rid);
            if (BridgeService.getInstance() != null) {
                BridgeService.getInstance().clearPendingApproval(rid);
            }
            Toast.makeText(context, "Denied command", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(context, "Send failed — open Bridge Remote to deny", Toast.LENGTH_SHORT).show();
        }
    }
}
