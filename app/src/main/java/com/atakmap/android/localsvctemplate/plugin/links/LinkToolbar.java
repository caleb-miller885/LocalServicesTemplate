package com.atakmap.android.localsvctemplate.plugin.links;

import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;

import com.atakmap.android.ipc.AtakBroadcast;
import com.atakmap.android.localsvctemplate.plugin.R;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.toolbar.IToolbarExtension2;
import com.atakmap.android.toolbar.Tool;
import com.atakmap.android.toolbar.ToolbarBroadcastReceiver;
import com.atakmap.android.tools.ActionBarView;

import java.util.List;

/**
 * The links toolbar, built like the zone toolbar: Generate links, Show/hide the links layer, and
 * Auto (calculate again whenever a ticked node moves). The two toggles are highlighted when on.
 */
public class LinkToolbar implements IToolbarExtension2 {

    public static final String ID = "com.atakmap.android.localsvctemplate.LINK_TOOLBAR";
    private static final int ON = 0x6633B5E5;   // highlight behind a toggle that's on

    private final Context pluginContext;
    private final LinkService links;
    private final ActionBarView bar;
    private final ImageButton visible;
    private final ImageButton auto;

    public LinkToolbar(Context pluginContext, MapView mv, LinkService links) {
        this.pluginContext = pluginContext;
        this.links = links;

        bar = new ActionBarView(mv.getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar.setPosition(ActionBarView.TOP_LEFT);

        button(R.drawable.ic_links, R.string.links_generate, v -> links.calculate());
        visible = button(R.drawable.ic_links_visible, R.string.links_visible,
                v -> links.setVisible(!links.isVisible()));
        auto = button(R.drawable.ic_links_auto, R.string.links_auto,
                v -> links.setAuto(!links.isAuto()));

        refresh();
        ToolbarBroadcastReceiver.getInstance().registerToolbar(ID, this);
    }

    /** Opens this toolbar, or closes it if it's open. */
    public static void toggle() {
        Intent i = new Intent(ToolbarBroadcastReceiver.SET_TOOLBAR);
        i.putExtra("toolbar", ID);
        AtakBroadcast.getInstance().sendBroadcast(i);
    }

    public void dispose() {
        if (ID.equals(ToolbarBroadcastReceiver.getInstance().getActive()))
            AtakBroadcast.getInstance().sendBroadcast(new Intent(ToolbarBroadcastReceiver.UNSET_TOOLBAR));
        ToolbarBroadcastReceiver.getInstance().unregisterToolbarComponent(ID);
    }

    private void refresh() {
        visible.setBackgroundColor(links.isVisible() ? ON : 0);
        auto.setBackgroundColor(links.isAuto() ? ON : 0);
    }

    private ImageButton button(int icon, int description, View.OnClickListener onClick) {
        float density = pluginContext.getResources().getDisplayMetrics().density;
        int size = Math.round(40 * density);   // ATAK's nav_child_button_size
        int pad = Math.round(6 * density);
        ImageButton b = new ImageButton(pluginContext);
        b.setImageDrawable(pluginContext.getDrawable(icon));
        b.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        b.setBackgroundColor(0);
        b.setPadding(pad, pad, pad, pad);
        b.setContentDescription(pluginContext.getString(description));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            b.setTooltipText(pluginContext.getString(description));
        b.setOnClickListener(v -> {
            onClick.onClick(v);
            refresh();
        });
        bar.addView(b, new LinearLayout.LayoutParams(size, size));
        return b;
    }

    @Override
    public ActionBarView getToolbarView() {
        return bar;
    }

    @Override
    public boolean hasToolbar() {
        return true;
    }

    @Deprecated
    @Override
    public List<Tool> getTools() {
        return null;
    }

    @Override
    public Drawable getToolbarIcon() {
        return pluginContext.getDrawable(R.drawable.ic_links);
    }

    @Override
    public void onToolbarVisible(boolean visible) {
        if (visible)
            refresh();
    }
}
