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
