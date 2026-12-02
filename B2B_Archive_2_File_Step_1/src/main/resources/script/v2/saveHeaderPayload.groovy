// This is Groovy Flowstep Version 2.x, running with Groovy runtime 4, Downgrade the script if older behaviour needed.
//
// Logs the incoming request to the message processing log (MPL) when the exchange property
// SaveHeaderPayload (externalized parameter, set in "Set RepositoryId") is 'true':
//  - every message header as custom header property (credential headers masked)
//  - the payload as attachment(s), depending on Content-Type:
//      text types (text/*, json, xml, form-urlencoded, ...)  -> one text attachment
//      multipart/*                                           -> one attachment per part
//                                                               (text parts as text, binary parts Base64)
//      anything else                                         -> text if valid UTF-8, otherwise Base64
// The body is put back as byte[] so the following steps can read it again.

package script.v2

import com.sap.it.script.v2.api.Message
import groovy.transform.Field

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

@Field static final int MAX_PAYLOAD_BYTES = 5 * 1024 * 1024
@Field static final int MAX_HEADER_VALUE = 1000
@Field static final Set<String> MASKED_HEADERS = ['authorization', 'proxy-authorization', 'cookie', 'set-cookie',
                                                  'x-csrf-token', 'sap_authheadervalue'] as Set

def Message processData(Message message) {
    if (!'true'.equalsIgnoreCase(message.getProperty('SaveHeaderPayload')?.toString()?.trim())) {
        return message
    }
    def messageLog = messageLogFactory?.getMessageLog(message)
    if (messageLog == null) {
        return message
    }

    logHeaders(message.getHeaders(), messageLog)

    byte[] bytes = message.getBody(byte[].class)
    if (bytes == null || bytes.length == 0) {
        return message
    }
    message.setBody(bytes)

    String suffix = ''
    byte[] data = bytes
    if (bytes.length > MAX_PAYLOAD_BYTES) {
        data = Arrays.copyOf(bytes, MAX_PAYLOAD_BYTES)
        suffix = " (truncated to ${MAX_PAYLOAD_BYTES} of ${bytes.length} bytes)"
    }

    String contentType = headerIgnoreCase(message.getHeaders(), 'Content-Type')
    String mime = mimeType(contentType)
    if (mime.startsWith('multipart/') && param(contentType, 'boundary')) {
        List<Map> parts = splitMultipart(data, param(contentType, 'boundary'))
        if (!parts.isEmpty()) {
            parts.eachWithIndex { Map part, int i -> attachPart(messageLog, part, i + 1, suffix) }
            return message
        }
    }
    attach(messageLog, "Payload${suffix}", data, mime, param(contentType, 'charset'))
    return message
}

void logHeaders(Map<String, Object> headers, def messageLog) {
    headers.keySet().sort().each { String name ->
        def value = headers.get(name)
        if (value == null) {
            return
        }
        String text = MASKED_HEADERS.contains(name.toLowerCase()) ? '***' : value.toString()
        if (text.isEmpty()) {
            text = '(empty)'
        } else if (text.length() > MAX_HEADER_VALUE) {
            text = text.substring(0, MAX_HEADER_VALUE) + '...'
        }
        messageLog.addCustomHeaderProperty(name, text)
    }
}

void attachPart(def messageLog, Map part, int index, String suffix) {
    String partType = part.headers['content-type']
    String disposition = part.headers['content-disposition']
    String name = param(disposition, 'name')
    String fileName = param(disposition, 'filename')
    String label = "Payload part ${index}" + (name ? " ${name}" : '') + (fileName ? " (${fileName})" : '') + suffix
    // form fields without own Content-Type are text (RFC 7578)
    String mime = partType ? mimeType(partType) : (fileName ? '' : 'text/plain')
    attach(messageLog, label, part.body as byte[], mime, param(partType, 'charset'))
}

void attach(def messageLog, String label, byte[] data, String mime, String charsetName) {
    Charset charset = charsetOf(charsetName)
    if (isText(mime)) {
        messageLog.addAttachmentAsString(label, new String(data, charset), mime)
        return
    }
    String text = strictDecode(data, charset)
    if (text != null) {
        messageLog.addAttachmentAsString(label, text, 'text/plain')
    } else {
        messageLog.addAttachmentAsString("${label} [Base64${mime ? ', ' + mime : ''}]".toString(),
                data.encodeBase64().toString(), 'text/plain')
    }
}

/** Splits a multipart body byte-exactly (ISO-8859-1 maps bytes 1:1); accepts CRLF and LF delimiters. */
List<Map> splitMultipart(byte[] data, String boundary) {
    String s = new String(data, StandardCharsets.ISO_8859_1)
    String delimiter = '--' + boundary
    List<Map> parts = []
    int pos = s.indexOf(delimiter)
    while (pos >= 0) {
        int start = pos + delimiter.length()
        if (s.startsWith('--', start)) {
            break
        }
        int next = s.indexOf(delimiter, start)
        if (next < 0) {
            next = s.length()
        }
        String segment = s.substring(start, next)
        segment = segment.replaceFirst('^[ \\t]*\\r?\\n', '')
        int headerEnd = segment.indexOf('\r\n\r\n')
        int bodyStart = headerEnd + 4
        int lfEnd = segment.indexOf('\n\n')
        if (headerEnd < 0 || (lfEnd >= 0 && lfEnd < headerEnd)) {
            headerEnd = lfEnd
            bodyStart = lfEnd + 2
        }
        if (headerEnd >= 0) {
            Map<String, String> headers = [:]
            segment.substring(0, headerEnd).split('\\r?\\n').each { String line ->
                int colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().toLowerCase()] = line.substring(colon + 1).trim()
                }
            }
            String body = segment.substring(bodyStart)
            if (next < s.length()) {
                body = body.replaceFirst('\\r?\\n$', '')
            }
            parts << [headers: headers, body: body.getBytes(StandardCharsets.ISO_8859_1)]
        }
        pos = next < s.length() ? next : -1
    }
    return parts
}

static String headerIgnoreCase(Map<String, Object> headers, String name) {
    def entry = headers.find { k, v -> k?.equalsIgnoreCase(name) }
    return entry?.value?.toString()
}

static String mimeType(String contentType) {
    return contentType ? contentType.split(';')[0].trim().toLowerCase() : ''
}

/** Parameter of a header value such as Content-Type or Content-Disposition (quoted or unquoted). */
static String param(String headerValue, String name) {
    if (!headerValue) {
        return null
    }
    def m = headerValue =~ /(?i)(?:^|;)\s*${name}\s*=\s*(?:"([^"]*)"|([^;\s]*))/
    return m.find() ? (m.group(1) != null ? m.group(1) : m.group(2)) : null
}

static boolean isText(String mime) {
    return mime && (mime.startsWith('text/') || mime.contains('json') || mime.contains('xml') ||
            mime == 'application/x-www-form-urlencoded' || mime.contains('javascript') || mime.contains('yaml'))
}

static Charset charsetOf(String name) {
    try {
        return name ? Charset.forName(name) : StandardCharsets.UTF_8
    } catch (Exception ignored) {
        return StandardCharsets.UTF_8
    }
}

/** Returns the decoded text if the bytes are valid in the charset and free of control characters, else null. */
static String strictDecode(byte[] data, Charset charset) {
    try {
        String text = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data)).toString()
        return text.find(/[\x00-\x08\x0E-\x1F]/) == null ? text : null
    } catch (CharacterCodingException ignored) {
        return null
    }
}
