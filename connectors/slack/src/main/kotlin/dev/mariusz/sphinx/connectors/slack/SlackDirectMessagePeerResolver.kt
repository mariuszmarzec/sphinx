package dev.mariusz.sphinx.connectors.slack

private val SLACK_USER_ID_PATTERN = Regex("^U[A-Z0-9]{4,30}$")

/**
 * Resolve the sole non-operator participant of a 1:1 DM from author IDs captured
 * inside that exact conversation. Names and conversation IDs are never identities.
 */
internal fun resolveOneToOneDmPeerId(
    operatorUserId: String,
    participantUserIds: Collection<String>,
): String? {
    if (!SLACK_USER_ID_PATTERN.matches(operatorUserId)) return null
    val peers = participantUserIds.asSequence()
        .filter(SLACK_USER_ID_PATTERN::matches)
        .filterNot { it == operatorUserId }
        .distinct()
        .take(2)
        .toList()
    return peers.singleOrNull()
}

/**
 * Candidate-only match for a visible DM sidebar row. Callers must still verify the
 * opened conversation's peer USER ID before sending; display text is never identity.
 */
internal fun directMessageSidebarNameMatches(
    rowLabel: String,
    displayName: String?,
    username: String?,
): Boolean {
    fun normalize(value: String): String =
        value.trim().removePrefix("@").lowercase().replace(Regex("\\s+"), " ")

    val normalizedLabel = normalize(rowLabel)
    if (normalizedLabel.isBlank()) return false
    return listOfNotNull(displayName, username)
        .map(::normalize)
        .filter(String::isNotBlank)
        .distinct()
        .any { candidate ->
            normalizedLabel == candidate ||
                normalizedLabel.startsWith("$candidate ") ||
                normalizedLabel.contains(" $candidate ") ||
                normalizedLabel.endsWith(" $candidate")
        }
}
