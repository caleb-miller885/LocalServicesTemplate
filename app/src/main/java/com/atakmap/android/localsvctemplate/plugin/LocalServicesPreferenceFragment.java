package com.atakmap.android.localsvctemplate.plugin;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.preference.Preference;
import android.preference.PreferenceCategory;
import android.preference.PreferenceManager;
import android.text.InputType;

import com.atakmap.android.gui.PanCheckBoxPreference;
import com.atakmap.android.gui.PanEditTextPreference;
import com.atakmap.android.gui.PanListPreference;
import com.atakmap.android.preference.PluginPreferenceFragment;
import com.example.calc.proto.Algorithm;
import com.example.calc.proto.CalcGrpc;
import com.example.calc.proto.ListAlgorithmsRequest;
import com.example.calc.proto.ListAlgorithmsResult;
import com.example.calc.proto.OptimiseRouteRequest;
import com.example.calc.proto.Parameter;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import io.grpc.stub.StreamObserver;

/**
 * The plugin's settings, under ATAK's Settings > Tool Preferences.
 *
 * <ul>
 * <li>The endpoint (on device, or a remote host:port) is fixed, so it's in res/xml/preferences.xml.</li>
 * <li>The optimisation algorithms and their settings come from the service. Each time the screen
 *     opens it calls ListAlgorithms and adds one preference per Parameter, of the kind its type
 *     needs. Nothing is cached: the screen shows what the service offers now.</li>
 * </ul>
 *
 * A parameter's value is stored under {@link #paramKey}, and {@link #applyTo} copies the chosen
 * algorithm's stored values into an OptimiseRouteRequest. Android stores a preference's default
 * the first time the screen shows it; until then nothing is stored, and the service uses its own
 * defaults (the same values). A value stored for a parameter the service has since dropped is
 * still sent, and the service ignores it.
 */
public class LocalServicesPreferenceFragment extends PluginPreferenceFragment {

    /** The Tool Preferences key. */
    public static final String KEY = "localsvc_preferences";
    public static final String LOCAL = "localsvc_local";
    public static final String REMOTE = "localsvc_remote";
    public static final String ALGORITHM = "localsvc_algorithm";
    private static final String ALGORITHMS_CATEGORY = "localsvc_algorithms";

    // ATAK makes this fragment again with the no-argument constructor (e.g. after rotation), so
    // what it needs is kept statically, set by the plugin when it registers the screen.
    private static Context pluginContext;
    private static Supplier<CalcGrpc.CalcStub> calc;

    public LocalServicesPreferenceFragment() {
        super(pluginContext, R.xml.preferences);
    }

    @SuppressLint("ValidFragment")
    public LocalServicesPreferenceFragment(Context context, Supplier<CalcGrpc.CalcStub> calcStub) {
        super(context, R.xml.preferences);
        pluginContext = context;
        calc = calcStub;
    }

    @Override
    public String getSubTitle() {
        return getSubTitle("Tool Preferences", pluginContext.getString(R.string.app_name));
    }

    /** Where a parameter's value is stored: localsvc_param/{algorithm id}/{parameter key}. */
    public static String paramKey(String algorithmId, String parameterKey) {
        return paramPrefix(algorithmId) + parameterKey;
    }

    private static String paramPrefix(String algorithmId) {
        return "localsvc_param/" + algorithmId + "/";
    }

    /** Puts the chosen algorithm, and every value stored for it, into the request. */
    public static void applyTo(Context atakContext, OptimiseRouteRequest.Builder request) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(atakContext);
        String algorithm = prefs.getString(ALGORITHM, "");   // "" = the service's first
        request.setAlgorithm(algorithm);
        String prefix = paramPrefix(algorithm);
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet())
            if (e.getKey().startsWith(prefix))   // a tick box stores a Boolean: "true"/"false"
                request.putParameters(e.getKey().substring(prefix.length()),
                        String.valueOf(e.getValue()));
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);   // the static XML

        PreferenceCategory category = (PreferenceCategory) findPreference(ALGORITHMS_CATEGORY);
        Preference status = new Preference(getActivity());
        status.setTitle(R.string.pref_algorithms_loading);
        category.addPreference(status);

        calc.get().withWaitForReady().withDeadlineAfter(10, TimeUnit.SECONDS)
                .listAlgorithms(ListAlgorithmsRequest.getDefaultInstance(),
                        new StreamObserver<ListAlgorithmsResult>() {
                            // on the UI thread (see GrpcChannels)
                            @Override
                            public void onNext(ListAlgorithmsResult result) {
                                if (getActivity() == null)
                                    return;   // the screen was closed before the reply came
                                category.removePreference(status);
                                render(category, result);
                            }

                            @Override
                            public void onError(Throwable t) {
                                if (getActivity() == null)
                                    return;
                                status.setTitle(R.string.pref_algorithms_failed);
                                status.setSummary(t.getMessage());
                            }

                            @Override
                            public void onCompleted() {
                            }
                        });
    }

    /** The algorithm list in the category, then a category of settings for each algorithm. */
    private void render(PreferenceCategory category, ListAlgorithmsResult result) {
        Context c = getActivity();   // ATAK's context: these preferences live in ATAK's screen
        int n = result.getAlgorithmsCount();
        if (n == 0)
            return;
        String[] names = new String[n], ids = new String[n];
        for (int i = 0; i < n; i++) {
            names[i] = result.getAlgorithms(i).getName();
            ids[i] = result.getAlgorithms(i).getId();
        }
        PanListPreference choose = new PanListPreference(c);
        choose.setKey(ALGORITHM);
        choose.setTitle(R.string.pref_algorithm);
        choose.setDialogTitle(R.string.pref_algorithm);
        choose.setSummary("%s");   // shows the chosen name
        choose.setEntries(names);
        choose.setEntryValues(ids);
        choose.setDefaultValue(ids[0]);   // set everything before adding: adding loads the value
        category.addPreference(choose);

        for (Algorithm a : result.getAlgorithmsList()) {
            PreferenceCategory settings = new PreferenceCategory(c);
            settings.setTitle(a.getName());
            getPreferenceScreen().addPreference(settings);   // added first: it holds the rest
            if (!a.getDescription().isEmpty()) {
                Preference about = new Preference(c);
                about.setSummary(a.getDescription());
                about.setSelectable(false);
                settings.addPreference(about);
            }
            for (Parameter p : a.getParametersList())
                settings.addPreference(preference(c, a.getId(), p));
        }
    }

    /** One preference for one parameter: a tick box, a list, or a text box for numbers. */
    private static Preference preference(Context c, String algorithmId, Parameter p) {
        Preference pref;
        switch (p.getType()) {
            case BOOL:
                pref = new PanCheckBoxPreference(c);
                pref.setDefaultValue(Boolean.parseBoolean(p.getDefaultValue()));
                break;
            case CHOICE: {
                String[] choices = p.getChoicesList().toArray(new String[0]);
                PanListPreference list = new PanListPreference(c);
                list.setEntries(choices);
                list.setEntryValues(choices);
                list.setDialogTitle(p.getName());
                list.setDefaultValue(p.getDefaultValue());
                pref = list;
                break;
            }
            default: {   // INT, DOUBLE
                PanEditTextPreference text = new PanEditTextPreference(c);
                text.getEditText().setInputType(p.getType() == Parameter.Type.DOUBLE
                        ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                                | InputType.TYPE_NUMBER_FLAG_SIGNED
                        : InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
                text.setDialogTitle(p.getName());
                text.setDefaultValue(p.getDefaultValue());
                pref = text;
                break;
            }
        }
        pref.setKey(paramKey(algorithmId, p.getKey()));
        pref.setTitle(p.getName());
        pref.setSummary(p.getDescription());
        return pref;
    }
}
