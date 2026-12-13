package com.kafkasl.phonewhisper

import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalLlmUiAndFormatsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        clearState()
    }

    @After fun tearDown() {
        clearState()
    }

    private fun clearState() {
        listOf("whisperpin", "dictai_formats", "dictation_history")
            .forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        ThemeModeController.apply(context, ThemeMode.SYSTEM)
        LfmModelStore(context).deleteInstalled()
        ShadowSettings.reset()
        ShadowLooper.idleMainLooper()
    }

    @Test fun `LocalLlmSettingsActivity renders cleanly in dark and light mode`() {
        for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
            PersistencePrefs(context).themeMode = mode
            ThemeModeController.apply(context, mode)
            val controller = Robolectric.buildActivity(LocalLlmSettingsActivity::class.java).setup()
            try {
                val activity = controller.get()
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val expectedPalette = ThemeTokens.palette(activity)
                val texts = descendants(root).filterIsInstance<TextView>()

                val back = texts.firstOrNull { it.text.toString() == "‹ Retour" }
                assertNotNull(back)
                assertEquals(expectedPalette.green, back!!.currentTextColor)

                val title = texts.firstOrNull { it.text.toString() == "Modèle local" }
                assertNotNull(title)
                assertEquals(expectedPalette.ink, title!!.currentTextColor)

                assertTrue(texts.any { it.text.toString() == LfmModelStore.MODEL_TITLE })
                assertTrue(texts.any { it.text.toString() == "Non installé" })

                val primaryButton = descendants(root).filterIsInstance<MaterialButton>()
                    .firstOrNull { it.text.toString() == "Télécharger" }
                assertNotNull(primaryButton)
                assertEquals(View.VISIBLE, primaryButton!!.visibility)
            } finally {
                controller.pause().stop().destroy()
            }
        }

        // Partial download shows "Reprendre" + "Supprimer le modèle", and deleting cleans up to "Non installé"
        val partialDir = java.io.File(context.noBackupFilesDir, "lfm3-format/download-${LfmModelStore.MODEL_SHA256.take(16)}")
        partialDir.mkdirs()
        java.io.File(partialDir, "model.part").writeBytes(ByteArray(2 * 1024 * 1024))
        val partialController = Robolectric.buildActivity(LocalLlmSettingsActivity::class.java).setup()
        try {
            val root = partialController.get().findViewById<ViewGroup>(android.R.id.content)
            val resumeBtn = descendants(root).filterIsInstance<MaterialButton>()
                .firstOrNull { it.text.toString() == "Reprendre" }
            val deleteBtn = descendants(root).filterIsInstance<MaterialButton>()
                .firstOrNull { it.text.toString() == "Supprimer le modèle" }
            assertNotNull(resumeBtn)
            assertNotNull(deleteBtn)
            assertEquals(View.VISIBLE, deleteBtn!!.visibility)

            assertTrue(deleteBtn.performClick())
            val textsAfterDelete = descendants(root).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(textsAfterDelete.contains("Non installé"))
            assertEquals(View.GONE, deleteBtn.visibility)
        } finally {
            partialController.pause().stop().destroy()
        }
    }

    @Test fun `OverlayService swipe menu offers one-shot modes and missing model keeps raw text`() {
        ShadowSettings.setCanDrawOverlays(true)

        val sensitiveGateway = object : InjectionController {
            override fun isActiveTargetSensitive(): Boolean = true
            override fun inject(text: String): InjectionResult = InjectionResult.Inserted
        }
        InjectionGateway.register(sensitiveGateway)

        val controller = Robolectric.buildService(OverlayService::class.java)
        val service = controller.create().get()
        try {
            invoke(service, "showButton")

            // 1) The upward-swipe menu announces the one-shot modes.
            invoke(service, "showQuickFormatMenu")
            val menu = field<ViewGroup>(service, "floatingMenu")
            val menuTexts = descendants(menu).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(menuTexts.contains("Mode de dictée   ×"))
            assertTrue(menuTexts.any { it.endsWith("Normal") })
            assertTrue(menuTexts.contains("Liste à puces"))
            assertTrue(menuTexts.contains("Mail"))
            assertTrue(menuTexts.contains("Mes notes & historique"))

            // 2) Selecting a model-backed mode without LFM3 installed demands the download
            // and leaves the session on Normal.
            val listOption = descendants(menu).filterIsInstance<TextView>()
                .firstOrNull { it.text.toString() == "Liste à puces" }
            assertNotNull("Expected Liste à puces option in quick format menu", listOption)
            var clickTarget: View = listOption!!
            while (!clickTarget.isClickable) clickTarget = clickTarget.parent as View
            assertTrue(clickTarget.performClick())
            ShadowLooper.idleMainLooper()
            val sessionController = field<DictationFormatSessionController>(service, "formatSession")
            assertEquals("normal", sessionController.currentMode().id)
            assertNull(field<View?>(service, "floatingMenu"))

            // 3) Missing local model preserves the raw transcript and reports the format stage.
            val session = object : DictationAsrSession {
                override fun acceptPcm16(buffer: ByteArray, length: Int) = Unit
                override fun finish(fullPcm: ByteArray) = TranscriptionEngine.Result("bonjour marie")
                override fun cancel() = Unit
                override fun cancelAndAwait() = true
            }
            val options = construct(
                "RecordingOptions",
                DictationLanguage.FRENCH,
                DictationAsrMode.STREAMING,
                NumberStyle.DIGITS,
                false,
                PostProcessingFormats.builtins.first { it.id == "email" },
            )
            val run = construct(
                "ActiveDictationRun",
                session,
                options,
                DictationPurpose.MESSAGE,
                DictationCancellationCoordinator(),
            )
            set(service, "activeRun", run)
            set(service, "purpose", DictationPurpose.MESSAGE)
            val capture = construct("RecordingCapture", run, byteArrayOf(1, 0), session, options)
            invoke(service, "processStoppedRecording", capture)
            ShadowLooper.idleMainLooper()

            assertEquals("Modèle local absent · texte brut inséré", field<String?>(run, "formatStage"))
        } finally {
            InjectionGateway.unregister(sensitiveGateway)
            controller.destroy()
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun construct(name: String, vararg args: Any): Any =
        Class.forName("${OverlayService::class.java.name}\$$name").declaredConstructors
            .single { it.parameterCount == args.size }.apply { isAccessible = true }.newInstance(*args)

    private fun invoke(target: Any, name: String, vararg args: Any): Any? = target.javaClass.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(target, *args)

    private fun set(target: Any, name: String, value: Any) = target.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(target, value)

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(target: Any, name: String): T = target.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(target) as T
}
