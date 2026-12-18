package app.grandvisor.playerpilot;

import android.app.Activity;
import android.graphics.Insets;
import android.view.View;
import android.view.WindowInsets;

final class PilotUi {
    private PilotUi(){}
    static int dp(Activity activity,int dp){return Math.round(dp*activity.getResources().getDisplayMetrics().density);}
    /** API 31+; target 36 enforces edge-to-edge. Apply insets exactly once
     * to the entire content, including D-pad focus targets. */
    static void install(Activity activity,View root){
        activity.getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((view,insets)->{
            Insets safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            view.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return WindowInsets.CONSUMED;
        });
        activity.setContentView(root);
        root.requestApplyInsets();
    }
}
