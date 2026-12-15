package app.noam.patches.chesscom.stockfish

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.noam.patches.chesscom.misc.extension.MainApplicationOnCreateFingerprint
import app.noam.patches.chesscom.shared.Constants
import app.noam.patches.chesscom.shared.markFeaturePatched
import app.noam.patches.chesscom.shared.indexOfFirstOrThrow
import app.noam.patches.chesscom.shared.methodReference
import com.android.tools.smali.dexlib2.Opcode

/** The extension's ShakeDetector class. */
private const val SHAKE_DETECTOR = "${Constants.EXTENSION_PACKAGE}/stockfish/ShakeDetector;"

@Suppress("unused")
val shakeDetectorPatch = bytecodePatch(
    name = "Shake to analyze",
    description = "Shake your phone during a game to get Stockfish's best move as a toast. " +
        "Requires Stockfish analysis to be enabled.",
) {
    compatibleWith(Constants.COMPATIBILITY)

    dependsOn(stockfishPatch)

    execute {
        markFeaturePatched("shakeToAnalyzePatched")

        // Add ShakeDetector initialization in MainApplication.onCreate after Utils.onApplicationCreate
        MainApplicationOnCreateFingerprint.method.apply {
            val superCall = indexOfFirstOrThrow(description = "super.onCreate()") {
                it.opcode == Opcode.INVOKE_SUPER
            }
            val utilsCall = indexOfFirstOrThrow(superCall + 1, description = "Utils.onApplicationCreate") {
                it.opcode == Opcode.INVOKE_STATIC && it.methodReference?.name == "onApplicationCreate"
            }
            addInstruction(
                utilsCall + 1,
                "invoke-static/range { p0 .. p0 }, $SHAKE_DETECTOR->init(Landroid/app/Application;)V",
            )
        }
    }
}