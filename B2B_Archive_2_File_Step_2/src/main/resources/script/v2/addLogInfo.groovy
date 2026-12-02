package script.v2

import com.sap.it.script.v2.api.Message

/*
 * Adds all message properties whose name starts with "b2b:" as custom header
 * properties to the MPL, plus ArchiveDirectory and ArchiveFileName (set by extractData.groovy) and
 * StartFromJMS (exchange property set to true by "Set StartFromJMS" after the JMS sender; false if not set).
 * Called in "Extract data" (before the queue) and in "SFTP Handler" after the file was written.
 */
def Message processData(Message message) {

    def messageLog = messageLogFactory.getMessageLog(message)
    if (messageLog != null) {
        message.getProperties().each { name, value ->
            if (name != null && name.toString().startsWith("b2b:") && value != null) {
                messageLog.addCustomHeaderProperty(name.toString(), value.toString())
            }
        }
        ["ArchiveDirectory", "ArchiveFileName"].each { name ->
            def value = message.getProperty(name)
            if (value != null) {
                messageLog.addCustomHeaderProperty(name, value.toString())
            }
        }
        def fromJms = message.getProperty("StartFromJMS")
        messageLog.addCustomHeaderProperty("StartFromJMS", fromJms?.toString()?.trim()?.equalsIgnoreCase("true") ? "true" : "false")
    }

    return message
}
