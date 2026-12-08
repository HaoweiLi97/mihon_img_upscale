package eu.kanade.tachiyomi.network

import org.w3c.dom.Document
import org.xml.sax.SAXException
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

fun parseDavDocument(input: InputStream): Document = DocumentBuilderFactory.newInstance()
    .apply { isNamespaceAware = true }
    .newDocumentBuilder()
    .apply { setEntityResolver { _, _ -> throw SAXException("External entities are unsupported") } }
    .parse(input)
