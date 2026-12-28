package com.tgc.sky.ui.text;

import static org.junit.Assert.*;

import android.app.Application;
import android.text.SpannableStringBuilder;
import android.widget.RelativeLayout;

import com.tgc.sky.GameActivity;
import com.tgc.sky.SystemUI_android;
import git.artdeell.skymodloader.FileSelector;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, manifest = Config.NONE, sdk = 34)
public class UiCompatibilityTest {
    private GameActivity activity;
    private LocalizationManager texts;
    private final ArrayList<Integer> freed = new ArrayList<>();

    @Before
    public void setup() {
        activity = Robolectric.buildActivity(GameActivity.class).get();
        RelativeLayout bridge = new RelativeLayout(activity);
        activity.setContentView(bridge);
        ReflectionHelpers.setField(activity, "m_relativeLayout", bridge);
        texts = new LocalizationManager(activity) {
            @Override public boolean FreeTextId(int id) {
                freed.add(id);
                return true;
            }
        };
    }

    @Test
    public void missingGameResourcesAndResolverHaveFallbacks() {
        assertEquals("new_key", texts.LocalizeString("new_key"));
        assertFalse(texts.HasLocalizedString("new_key"));
        assertEquals("", activity.ResolveTemplateArgs("{{Seasons::season}}"));
        assertEquals("", activity.ResolveTemplateArgs("{{Events::event}}"));
    }

    @Test
    public void optionalJniMethodsMatchNativeSignatures() throws Exception {
        for (String type : new String[]{"Success", "SuccessStrong", "Warning", "Error",
                "Selection", "ImpactLight", "Impact", "ImpactHeavy"}) {
            checkBridgeMethod(SystemUI_android.class, "HapticFeedback" + type, false);
        }
        checkBridgeMethod(SystemUI_android.class, "shareFile", false, String.class, String.class);
        checkBridgeMethod(FileSelector.class, "nselectFileMulti", true,
                String[].class, long.class, boolean.class);
        checkBridgeMethod(FileSelector.class, "nselectFileMultiNamed", true,
                String[].class, long.class, boolean.class, String.class);
        checkBridgeMethod(FileSelector.class, "nselectFiles", true, String[].class, long.class);
    }

    private static void checkBridgeMethod(Class<?> owner, String name, boolean isStatic,
                                          Class<?>... arguments) throws Exception {
        Method method = owner.getMethod(name, arguments);
        assertEquals(name, boolean.class, method.getReturnType());
        assertEquals(name, isStatic, Modifier.isStatic(method.getModifiers()));
    }

    @Test
    public void cyclicTextKeepsRepeatedSiblingsAndFreesEachSlotOnce() {
        texts.SetLocalizedTextCompounded(1, new int[]{2, -1, 3});
        texts.SetLocalizedTextCompounded(2, new int[]{513, 3});
        texts.SetPreLocalizedText(3, "ok");
        assertEquals("okok", texts.GetLocalizedTextFromTextId(1));
        texts.FreeLocalizedText(1);
        assertEquals(Arrays.asList(3, 2, 1), freed);
        assertNull(texts.GetLocalizedTextFromTextId(1));
    }

    @Test
    public void substitutionsTreatArgumentsAsLiteralText() {
        TextLabelManager labels = new TextLabelManager(activity, texts, null);
        SpannableStringBuilder value = new SpannableStringBuilder("{{1}}/{{2}}/{{3}}/{{1}}");
        labels.ApplyTextArgs(value, new ArrayList<>(Arrays.asList("{{1}}{{2}}", 42, null)));
        assertEquals("{{1}}{{2}}/42//{{1}}{{2}}", value.toString());
    }

    @Test
    public void staleLabelUpdatesReturnArgumentsToPool() {
        TextLabelManager labels = new TextLabelManager(activity, texts, null);
        int size = labels.m_argsPool.size();
        for (int id : new int[]{-1, 128, 255, 0}) {
            TextLabelArgs args = labels.GetTextLabelArgs();
            args.labelId = id;
            labels.UpdateTextLabel(args);
            assertEquals(size, labels.m_argsPool.size());
        }
    }

    @Test
    public void partialGamepadMappingsPublishOnlyCompletePairs() {
        Markup markup = new Markup(activity);
        markup.SetGamepadButtonMap(new String[]{"a", "b"}, new String[]{"Jump"});
        Map<String, String> map = ReflectionHelpers.getField(markup, "m_buttonMap");
        assertEquals(1, map.size());
        assertEquals("Jump", map.get("a"));
        markup.SetGamepadButtonMap(null, null);
        assertTrue(ReflectionHelpers.<Map<?, ?>>getField(markup, "m_buttonMap").isEmpty());
    }

    @Test
    public void unknownUiValuesUseDefaultsWithoutOpeningScanner() {
        SystemUI_android ui = new SystemUI_android(activity);
        assertEquals(-1, ui.ShowCodeScanner(-1));
        assertEquals(-1, ui.ShowCodeScanner(999));
        assertFalse(ui.IsAnyDialogShowing());
        TextLabelManager labels = new TextLabelManager(activity, texts, null) {
            @Override public void AddTextLabel(int id) {}
        };
        ReflectionHelpers.setField(ui, "m_textLabelManager", labels);
        ui.AddTextLabel(1, true, true, false, false, false, 12, 1, false, 0, false,
                999, new float[]{1, 0, 0}, null, 0, new float[0], null, 0, 0, 0,
                -1, 999, false, 0, 0, 0, 0, 0, 0, 0, 0, false, false, 2, false);
        TextLabel label = labels.GetTextLabel(1);
        assertEquals(SystemHAlignment.ALIGN_H_CENTER, label.attrs.textAlignment);
        assertEquals(SystemHAlignment.ALIGN_H_LEFT, label.pos.h);
        assertEquals(SystemVAlignment.ALIGN_V_BOTTOM, label.pos.v);
        assertArrayEquals(new float[]{1, 0, 0, 1}, label.attrs.textColor, 0);
        assertEquals(4, label.attrs.bgColor.length);
        assertEquals(4, label.attrs.shadowColor.length);
        assertEquals(2, label.attrs.shadowOffset.length);
    }
}
