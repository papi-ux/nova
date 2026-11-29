package com.papi.nova.launcherexport

import java.io.StringReader
import java.io.StringWriter
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

/**
 * ES-DE's side of the export: a `nova` custom system that opens `.art` entries in Nova, the rule
 * that finds whichever Nova package is installed, and where its covers go. Both files are merged
 * into the user's own `custom_systems` files: Nova's system and emulator are replaced, everything
 * else is kept, and a file Nova cannot read safely is left as it is.
 *
 * The system and rule shapes follow RamazanKara/nightjar at 0659cd2e (FrontendEntry.java), GPL-3.0.
 */
object NovaLauncherEsDe {
    const val CUSTOM_SYSTEMS_DIR = "custom_systems"
    const val SYSTEMS_FILE = "es_systems.xml"
    const val FIND_RULES_FILE = "es_find_rules.xml"
    const val SYSTEM_NAME = NovaLauncherTarget.FOLDER_NAME
    const val EMULATOR_NAME = "NOVA"

    /** Covers, relative to the ES-DE folder: `downloaded_media/nova/covers/<entry name>.jpg`. */
    val COVERS_DIR = listOf("downloaded_media", SYSTEM_NAME, "covers")

    /** Larger than any ES-DE configuration file; anything bigger is not read. */
    const val MAX_BYTES = 1024 * 1024

    sealed interface Merge {
        data class Merged(val text: String) : Merge
        data class Refused(val reason: String) : Merge
    }

    fun systemBlock(): String =
        """
        |<system>
        |        <name>$SYSTEM_NAME</name>
        |        <fullname>Nova</fullname>
        |        <path>%ROMPATH%/$SYSTEM_NAME</path>
        |        <extension>.art .ART</extension>
        |        <command label="Nova">%EMULATOR_$EMULATOR_NAME% %ACTIVITY_CLEAR_TASK% %ACTIVITY_CLEAR_TOP% %ACTION%=android.intent.action.VIEW %DATA%=%ROMPROVIDER%</command>
        |        <platform>pc</platform>
        |        <theme>windows</theme>
        |    </system>
        """.trimMargin()

    fun findRuleBlock(packages: List<String>): String = buildString {
        append("<emulator name=\"").append(EMULATOR_NAME).append("\">\n")
        append("        <!-- Nova game streaming client, the installed package first -->\n")
        append("        <rule type=\"androidpackage\">\n")
        for (pkg in packages) {
            append("            <entry>").append(NovaLauncherTarget.component(pkg)).append("</entry>\n")
        }
        append("        </rule>\n")
        append("    </emulator>")
    }

    fun mergeSystems(existing: String?): Merge =
        merge(existing, root = "systemList", tag = "system", block = systemBlock()) { element ->
            element.childElements().firstOrNull { it.tagName == "name" }?.textContent?.trim() == SYSTEM_NAME
        }

    fun mergeFindRules(existing: String?, packages: List<String>): Merge =
        merge(existing, root = "ruleList", tag = "emulator", block = findRuleBlock(packages)) { element ->
            element.getAttribute("name") == EMULATOR_NAME
        }

    private fun merge(
        existing: String?,
        root: String,
        tag: String,
        block: String,
        ours: (Element) -> Boolean,
    ): Merge {
        // A new file goes through the same writer as a merged one, so the next run finds it unchanged.
        val source = if (existing.isNullOrBlank()) "<?xml version=\"1.0\"?>\n<$root>\n</$root>\n" else existing
        if (source.length > MAX_BYTES) return Merge.Refused("too large")
        val upper = source.uppercase(Locale.ROOT)
        // ES-DE needs no DTD, and Nova never resolves entities from files or the network.
        if ("<!DOCTYPE" in upper || "<!ENTITY" in upper) return Merge.Refused("has a DTD")
        return try {
            val builder = safeBuilder()
            val document = builder.parse(InputSource(StringReader(source.removePrefix("\uFEFF"))))
            val parent = document.documentElement
            if (parent.tagName != root) return Merge.Refused("is not a $root")
            val replacement = document.importNode(
                builder.parse(InputSource(StringReader(block))).documentElement,
                true,
            )
            var replaced = false
            for (child in parent.childElements().toList()) {
                if (child.tagName != tag || !ours(child)) continue
                if (replaced) {
                    parent.removeChild(child)
                } else {
                    parent.replaceChild(replacement, child)
                    replaced = true
                }
            }
            if (!replaced) {
                parent.appendChild(document.createTextNode("    "))
                parent.appendChild(replacement)
                parent.appendChild(document.createTextNode("\n"))
            }
            val transformer = TransformerFactory.newInstance().newTransformer()
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            val out = StringWriter()
            transformer.transform(DOMSource(document), StreamResult(out))
            Merge.Merged(out.toString().replace("\r\n", "\n"))
        } catch (e: SAXException) {
            Merge.Refused("is not well-formed XML")
        } catch (e: Exception) {
            Merge.Refused("could not be merged")
        }
    }

    private fun safeBuilder(): DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isValidating = false
        factory.isExpandEntityReferences = false
        runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        return factory.newDocumentBuilder().apply {
            setEntityResolver { _, _ -> throw SAXException("external entities are not read") }
            // Fail quietly: the default handler prints a user's broken file to the log.
            setErrorHandler(object : org.xml.sax.ErrorHandler {
                override fun warning(exception: org.xml.sax.SAXParseException) = Unit
                override fun error(exception: org.xml.sax.SAXParseException) = throw exception
                override fun fatalError(exception: org.xml.sax.SAXParseException) = throw exception
            })
        }
    }

    private fun Element.childElements(): Sequence<Element> = sequence {
        var node = firstChild
        while (node != null) {
            if (node is Element) yield(node)
            node = node.nextSibling
        }
    }
}
