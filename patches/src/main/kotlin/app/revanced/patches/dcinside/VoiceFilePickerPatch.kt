package app.revanced.patches.dcinside

import app.revanced.patcher.patch.bytecodePatch
import app.revanced.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
/**
 * Adds an "upload an audio file" source to the DCInside voice-reply composer's 녹음하기 (record) tab.
 *
 * See local/notes/voice-file-picker-spec.md: the user picks an audio file, which is normalized to the
 * MPEG-4/AAC clip the recorder itself produces (copied when it already is one, remuxed when the AAC
 * sits in another container, transcoded otherwise) and presented as a finished recording, so the
 * existing submit path uploads it unchanged. The "원본 오디오 포맷 강제 사용" setting registered below
 * skips normalizing entirely and uploads the picked bytes as they are.
 *
 * Runtime logic lives in the extension (extensions/dcinside .../voice), prebuilt to
 * dcinside/voice-file-picker.rve. The composer view (com.dcinside.app.voice, obfuscated) exposes
 * getInputRecord()/getInputType() under their real Kotlin names; only the private stop/finalize
 * (which sets PLAY_STATE + reads duration) is obfuscated, so this patch injects two stable-named
 * accessors the extension calls reflectively:
 *   - revancedVoiceTarget()  -> getInputRecord() (the cache File recording writes / upload reads)
 *   - revancedVoiceFinalize() -> the view's own stop/finalize
 * and wires the upload button by calling VoiceFilePicker.attach(this) at the end of the constructor.
 */

/** Adds the upload button to the record tab and registers the picker proxy activity. */
val voiceFilePickerResourcePatch = resourcePatch(
    name = "Voice reply file upload resources",
    description = "Layout + manifest changes for the voice-reply audio file picker.",
    use = false,
) {
    compatibleWith(DCINSIDE_PACKAGE)

    dependsOn(fixDanglingAttributesResourcePatch)

    apply {
        // 1. Add an upload ImageView to the left of the round record button, inside the record area.
        document("res/layout/view_voice_recorder_body.xml").use { doc ->
            val recordArea = checkNotNull(
                doc.elementById(
                    "voice_recorder_input_record",
                    "androidx.constraintlayout.widget.ConstraintLayout",
                ),
            ) {
                "voice_recorder_input_record not found — voice composer layout changed"
            }

            val upload = doc.createElement("ImageView").apply {
                androidAttr("id", "@+id/voice_recorder_file_pick")
                androidAttr("layout_width", "42dp")
                androidAttr("layout_height", "42dp")
                androidAttr("padding", "9dp")
                androidAttr("scaleType", "fitCenter")
                androidAttr("src", "@drawable/ico_folder")
                androidAttr("tint", "?attr/icTintNormal")
                androidAttr("background", "?android:attr/selectableItemBackgroundBorderless")
                androidAttr("contentDescription", "@null")
                androidAttr("layout_marginEnd", "12dp")
                appAttr("layout_constraintEnd_toStartOf", "@id/voice_recorder_icon")
                appAttr("layout_constraintTop_toTopOf", "@id/voice_recorder_icon")
                appAttr("layout_constraintBottom_toBottomOf", "@id/voice_recorder_icon")
            }
            recordArea.appendChild(upload)

            // A slim conversion progress bar across the bottom of the record area (81dp tall, so
            // there is room below the 42dp record button). Hidden until an import converts something;
            // VoiceFilePicker drives it.
            val progress = doc.createElement("ProgressBar").apply {
                androidAttr("id", "@+id/voice_recorder_convert_progress")
                setAttribute("style", "@style/Widget.AppCompat.ProgressBar.Horizontal")
                androidAttr("layout_width", "0dp")
                androidAttr("layout_height", "4dp")
                androidAttr("visibility", "gone")
                androidAttr("max", "100")
                androidAttr("progressTint", "?attr/colorAccent")
                androidAttr("indeterminateTint", "?attr/colorAccent")
                androidAttr("layout_marginStart", "25dp")
                androidAttr("layout_marginEnd", "25dp")
                androidAttr("layout_marginBottom", "6dp")
                appAttr("layout_constraintStart_toStartOf", "parent")
                appAttr("layout_constraintEnd_toEndOf", "parent")
                appAttr("layout_constraintBottom_toBottomOf", "parent")
            }
            recordArea.appendChild(progress)
        }

        // 2. Register the transparent picker proxy activity (extension class).
        document("AndroidManifest.xml").use { doc ->
            doc.addManifestActivity(
                name = "app.revanced.extension.dcinside.voice.AudioPickerActivity",
                theme = "@android:style/Theme.Translucent.NoTitleBar",
            )
        }
    }
}

val voiceFilePickerPatch = bytecodePatch(
    name = "Voice reply file upload",
    description = "Adds an upload button to the voice-reply record tab so an existing audio file " +
        "can be sent as a voice reply, like a recording. Audio that is not already the MPEG-4/AAC " +
        "the recorder writes is converted, unless the ReVanced settings say to keep it as-is.",
    use = true,
) {
    compatibleWith(DCINSIDE_PACKAGE)

    dependsOn(voiceFilePickerResourcePatch, revancedSettingsPatch)

    extendWith("dcinside/voice-file-picker.rve")

    apply {
        // Key and default are read back by VoiceFilePicker.KEY_FORCE_ORIGINAL_FORMAT.
        addSwitchSetting(
            key = "voice_force_original_format",
            title = "원본 오디오 포맷 강제 사용",
            summary = "변환하지 않고 고른 파일을 그대로 올립니다. 서버가 받아주는 포맷인지는 보장되지 않습니다.",
            defaultValue = false,
        )

        // The composer view extends FrameLayout and keeps the real public getInputRecord():File
        // even when R8 repackages the class out of com.dcinside.app.voice (5.3.32+).
        val voiceClass = singleClass("VoiceRecordView (getInputRecord)") { classDef ->
            classDef.superclass == "Landroid/widget/FrameLayout;" &&
                classDef.methods.any { it.name == "getInputRecord" && it.returnType == "Ljava/io/File;" }
        }

        val mutableClass = classDefs.getOrReplaceMutable(voiceClass)
        val voiceType = mutableClass.type

        // Stop/finalize is the only void no-arg method that reads via MediaMetadataRetriever.
        // R8 may publicize it (5.3.32+), so dispatch with invoke-direct only when private.
        val finalizeMethod = mutableClass.methods.single { method ->
            method.returnType == "V" &&
                method.parameters.isEmpty() &&
                method.name != "<init>" &&
                method.referencesClass("Landroid/media/MediaMetadataRetriever;")
        }
        val finalizeInvoke = if (AccessFlags.PRIVATE.isSet(finalizeMethod.accessFlags)) {
            "invoke-direct"
        } else {
            "invoke-virtual"
        }

        check(mutableClass.methods.none {
            it.name == "revancedVoiceTarget" || it.name == "revancedVoiceFinalize"
        }) { "voice accessors already present; patch applied twice?" }

        // File revancedVoiceTarget() { return getInputRecord(); }
        mutableClass.addPublicNoArgMethod(
            name = "revancedVoiceTarget",
            returnType = "Ljava/io/File;",
            registers = 2,
            smali = """
                invoke-virtual { p0 }, $voiceType->getInputRecord()Ljava/io/File;
                move-result-object v0
                return-object v0
            """,
        )

        // void revancedVoiceFinalize() { <stop/finalize>(); } — presents the imported clip as recorded.
        mutableClass.addPublicNoArgMethod(
            name = "revancedVoiceFinalize",
            returnType = "V",
            registers = 1,
            smali = """
                $finalizeInvoke { p0 }, $voiceType->${finalizeMethod.name}()V
                return-void
            """,
        )

        // Wire the upload button before the constructor returns (after layout inflation).
        // R8 narrows the parameter from Context to Activity in 5.3.32+ and places cold ViewBinding
        // throw blocks after return-void; invoke-static/range handles >15 registers cleanly.
        val constructor = mutableClass.methods.single { method ->
            method.name == "<init>" &&
                method.parameterTypeNames().let {
                    it == listOf("Landroid/content/Context;") || it == listOf("Landroid/app/Activity;")
                }
        }
        constructor.insertBeforeReturnVoid(
            "invoke-static/range { p0 .. p0 }, " +
                "Lapp/revanced/extension/dcinside/voice/VoiceFilePicker;->attach(Landroid/view/View;)V",
        )
    }
}
