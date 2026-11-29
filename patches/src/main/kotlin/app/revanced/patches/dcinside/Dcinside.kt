package app.revanced.patches.dcinside

import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableClassDef
import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableMethod
import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.extensions.instructions
import app.revanced.patcher.patch.BytecodePatchContext
import app.revanced.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.Reference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import org.w3c.dom.Document
import org.w3c.dom.Element

internal const val DCINSIDE_PACKAGE = "com.dcinside.app.android"

/**
 * Removes dangling XML attributes whose definitions were stripped from `attrs.xml` by AGP resource
 * shrinking.
 *
 * Starting in 5.3.32, `MenuPageIndicator` no longer reads `app:deletable`, so AGP strips
 * `<attr name="deletable">` from `resources.arsc` while leaving `app:deletable="true"` in
 * `res/layout/view_menu_recents.xml`. The Android runtime ignores it, but `aapt2 link` fails as soon
 * as any resource patch re-links the APK.
 */
val fixDanglingAttributesResourcePatch = resourcePatch(
    name = "Fix dangling resource attributes",
    description = "Removes attributes stripped from attrs.xml that break aapt2 resource linking.",
    use = false,
) {
    compatibleWith(DCINSIDE_PACKAGE)

    apply {
        val attrsFile = get("res/values/attrs.xml", copy = false)
        if (attrsFile.exists() && attrsFile.readText().contains("""name="deletable"""")) {
            return@apply
        }

        val layoutPath = "res/layout/view_menu_recents.xml"
        if (!get(layoutPath, copy = false).exists()) return@apply

        document(layoutPath).use { doc ->
            val nodes = doc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as Element
                if (element.hasAttribute("app:deletable")) {
                    element.removeAttribute("app:deletable")
                }
            }
        }
    }
}

internal fun Element.androidAttr(name: String, value: String) = setAttribute("android:$name", value)

internal fun Element.appAttr(name: String, value: String) = setAttribute("app:$name", value)

/**
 * Finds the first element with the given resource id name.
 *
 * apktool decodes ids as `@id/...` while jadx shows `@+id/...`, and Patcher's DOM parser is not
 * namespace-aware, so match the attribute value after the last `/`.
 */
internal fun Document.elementById(id: String, tagName: String = "*"): Element? {
    val nodes = getElementsByTagName(tagName)
    for (i in 0 until nodes.length) {
        val element = nodes.item(i) as Element
        if (element.getAttribute("android:id").substringAfterLast('/') == id) {
            return element
        }
    }
    return null
}

internal fun Document.addManifestActivity(
    name: String,
    exported: Boolean = false,
    theme: String? = null,
) {
    val application = getElementsByTagName("application").item(0) as Element
    val activity = createElement("activity").apply {
        androidAttr("name", name)
        if (theme != null) androidAttr("theme", theme)
        androidAttr("exported", exported.toString())
    }
    application.appendChild(activity)
}

internal fun Method.parameterTypeNames(): List<String> = parameterTypes.map(CharSequence::toString)

internal fun Method.references(): Sequence<Reference> =
    implementation?.instructions?.asSequence()
        ?.mapNotNull { (it as? ReferenceInstruction)?.reference }
        ?: emptySequence()

internal fun Method.invokes(classType: String, methodName: String): Boolean =
    references().any { ref ->
        ref is MethodReference && ref.definingClass == classType && ref.name == methodName
    }

internal fun Method.referencesString(value: String): Boolean =
    references().any { ref -> ref is StringReference && ref.string == value }

internal fun Method.referencesClass(classType: String): Boolean =
    references().any { ref ->
        when (ref) {
            is TypeReference -> ref.type == classType
            is MethodReference -> ref.definingClass == classType
            is FieldReference -> ref.definingClass == classType
            else -> false
        }
    }

internal fun BytecodePatchContext.singleClass(
    what: String,
    predicate: (ClassDef) -> Boolean,
): ClassDef {
    val matches = classDefs.filter(predicate)
    return matches.singleOrNull()
        ?: error("expected exactly one $what, found ${matches.size} ${matches.map { it.type }}")
}

internal fun BytecodePatchContext.singleMethod(
    what: String,
    predicate: (ClassDef, Method) -> Boolean,
): Pair<ClassDef, Method> {
    val matches = classDefs.flatMap { classDef ->
        classDef.methods.filter { predicate(classDef, it) }.map { classDef to it }
    }
    return matches.singleOrNull()
        ?: error(
            "expected exactly one $what, found ${matches.size} " +
                "${matches.map { (c, m) -> "${c.type}->${m.name}" }}",
        )
}

internal fun MutableClassDef.findMethod(method: Method): MutableMethod =
    methods.single {
        it.name == method.name &&
            it.parameterTypeNames() == method.parameterTypeNames() &&
            it.returnType == method.returnType
    }

internal fun MutableClassDef.addPublicNoArgMethod(
    name: String,
    returnType: String,
    registers: Int,
    smali: String,
) {
    val method = MutableMethod(
        ImmutableMethod(
            type,
            name,
            emptyList(),
            returnType,
            AccessFlags.PUBLIC.value,
            null,
            null,
            ImmutableMethodImplementation(registers, emptyList(), null, null),
        ),
    )
    method.addInstructions(0, smali)
    methods.add(method)
}

/**
 * Inserts [smali] immediately before every `return-void` in this method.
 *
 * R8 places cold `throw` blocks (such as ViewBinding null checks) after `return-void`, so inserting
 * at `instructions.lastIndex` would land in unreachable code.
 */
internal fun MutableMethod.insertBeforeReturnVoid(smali: String) {
    val returnIndices = instructions.withIndex()
        .filter { it.value.opcode == Opcode.RETURN_VOID }
        .map { it.index }
    check(returnIndices.isNotEmpty()) { "$definingClass->$name has no return-void instruction" }
    for (index in returnIndices.asReversed()) {
        addInstructions(index, smali)
    }
}
