package dev.mariusz.sphinx.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import dev.mariusz.sphinx.application.ConnectorHealthSnapshot
import dev.mariusz.sphinx.application.ConnectorHealthState
import dev.mariusz.sphinx.application.ConnectorHealthTracker
import dev.mariusz.sphinx.application.EmojiReactionProposal
import dev.mariusz.sphinx.application.EmojiReactionProposalService
import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.application.InboxService
import dev.mariusz.sphinx.application.ManualSendConfirmationService
import dev.mariusz.sphinx.application.ManualSendConfirmationResult
import dev.mariusz.sphinx.application.ManualSendProposal
import dev.mariusz.sphinx.domain.InboxItem
import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.security.OutboundDenialNotification
import dev.mariusz.sphinx.security.OutboundDenialNotificationStore
import dev.mariusz.sphinx.mcp.LocalMcpHost
import dev.mariusz.sphinx.mcp.McpHostDiagnostics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI

fun main(args: Array<String>) {
    DesktopCrashDiagnostics.install()
    val slackBackendMode = SlackBackendMode.fromArguments(args)
    DesktopCrashDiagnostics.recordLifecycleEvent("SLACK_BACKEND_${slackBackendMode.name}_SELECTED")
    if (args.firstOrNull() == "api" && args.getOrNull(1) in setOf(
            "login", "accounts", "logout", "users", "resolve", "conversations", "open",
        )
    ) {
        val apiCommand = args.drop(1)
        val exitCode = when (apiCommand.firstOrNull()) {
            "login", "accounts", "logout" -> SlackApiOAuthCommand.execute(apiCommand)
            else -> SlackApiDirectoryCommand.execute(apiCommand)
        }
        DesktopCrashDiagnostics.recordMainReturnedCleanly()
        if (exitCode != 0) kotlin.system.exitProcess(exitCode)
        return
    }
    if (args.firstOrNull() == "--export-diagnostics") {
        val destination = args.getOrNull(1)?.let { java.nio.file.Path.of(it) }
            ?: java.nio.file.Path.of(
                System.getProperty("user.home"),
                "Sphinx-diagnostics-${java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now())}.zip",
            )
        val exported = SphinxDesktopRuntime.exportDiagnostics(destination)
        println("Sphinx diagnostic support bundle exported: ${exported.fileName}")
        DesktopCrashDiagnostics.recordMainReturnedCleanly()
        return
    }

    DesktopCrashDiagnostics.recordLifecycleEvent("RENDERER_BOOTSTRAP_START")
    DesktopRendererBootstrap.applyWslDefault()
    DesktopCrashDiagnostics.recordLifecycleEvent("RENDERER_BOOTSTRAP_COMPLETE")
    DesktopCrashDiagnostics.recordLifecycleEvent("COMPOSE_APPLICATION_STARTING")

    application {
        Window(
            onCloseRequest = {
                DesktopCrashDiagnostics.recordLifecycleEvent("WINDOW_CLOSE_REQUESTED")
                exitApplication()
            },
            title = "Sphinx — Slack Inbox",
        ) {
            MaterialTheme {
                SphinxRoot(slackBackendMode)
            }
        }
    }
    DesktopCrashDiagnostics.recordLifecycleEvent("COMPOSE_APPLICATION_EXITED")
    DesktopCrashDiagnostics.recordMainReturnedCleanly()
}

@Composable
private fun SphinxRoot(backendMode: SlackBackendMode) {
    val runtime = remember {
        DesktopCrashDiagnostics.recordLifecycleEvent("RUNTIME_CREATE_STARTING")
        SphinxDesktopRuntime.create(backendMode).also { rt ->
            DesktopCrashDiagnostics.recordLifecycleEvent("RUNTIME_CREATED")
            // Register shutdown hook for SIGTERM/SIGINT and uncaught exception paths
            DesktopShutdownHook.register(rt)
        }
    }
    DisposableEffect(runtime) {
        DesktopCrashDiagnostics.recordLifecycleEvent("RUNTIME_STARTING")
        runtime.start()
        DesktopCrashDiagnostics.recordLifecycleEvent("RUNTIME_STARTED")
        onDispose {
            DesktopCrashDiagnostics.recordLifecycleEvent("RUNTIME_DISPOSING")
            // The shutdown hook will also attempt close; close() is idempotent
            runtime.close()
            DesktopCrashDiagnostics.recordLifecycleEvent("RUNTIME_CLOSED")
        }
    }
    val inboxService = remember(runtime) { InboxService(runtime.repository) }
    InboxScreen(
        inboxService,
        runtime.startupMessage,
        runtime.healthTracker,
        runtime.outboundAuditStore,
        runtime.mcpHost,
        runtime.manualSendConfirmationService,
        runtime.emojiReactionProposalService,
        runtime.sendMessagesSupported,
    )
}

@Composable
private fun InboxScreen(
    inboxService: InboxService,
    runtimeStatus: String?,
    healthTracker: ConnectorHealthTracker,
    outboundAuditStore: OutboundDenialNotificationStore,
    mcpHost: LocalMcpHost?,
    manualSendConfirmationService: ManualSendConfirmationService?,
    emojiReactionProposalService: EmojiReactionProposalService?,
    sendMessagesSupported: Boolean,
) {
    val scope = rememberCoroutineScope()
    var inboxItems by remember { mutableStateOf<List<InboxItem>>(emptyList()) }
    var selectedId by remember { mutableStateOf<InboxItemId?>(null) }
    var suggestedReply by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val copyMessage: (String) -> Unit = { message ->
        runCatching { copyToSystemClipboard(message) }
            .onFailure { errorMessage = it.message ?: "Could not copy message to the clipboard." }
    }
    var healthSnapshot by remember { mutableStateOf(healthTracker.snapshot()) }
    var outboundNotifications by remember { mutableStateOf<List<OutboundDenialNotification>>(emptyList()) }
    var notificationError by remember { mutableStateOf<String?>(null) }
    var mcpDiagnostics by remember { mutableStateOf<McpHostDiagnostics?>(mcpHost?.diagnostics()) }
    var manualSendProposals by remember { mutableStateOf<List<ManualSendProposal>>(emptyList()) }
    var manualSendStatus by remember { mutableStateOf<String?>(null) }
    var reactionProposals by remember { mutableStateOf<List<EmojiReactionProposal>>(emptyList()) }
    var reactionStatus by remember { mutableStateOf<String?>(null) }

    suspend fun refresh() {
        runCatching { inboxService.getInboxItems() }
            .onSuccess { items ->
                inboxItems = items
                if (selectedId == null || items.none { it.id == selectedId }) {
                    selectedId = items.firstOrNull()?.id
                }
                suggestedReply = items.firstOrNull { it.id == selectedId }?.suggestedReply.orEmpty()
                errorMessage = null
            }
            .onFailure { errorMessage = it.message ?: "Could not load inbox." }
        runCatching { outboundAuditStore.listNotifications(unreadOnly = true) }
            .onSuccess {
                outboundNotifications = it
                notificationError = null
            }
            .onFailure { notificationError = it.message ?: "Could not load outbound notifications." }
        runCatching { manualSendConfirmationService?.pendingProposals().orEmpty() }
            .onSuccess { manualSendProposals = it }
            .onFailure { manualSendStatus = "Could not load prepared message proposals." }
        runCatching { emojiReactionProposalService?.proposalsForOperator().orEmpty() }
            .onSuccess { reactionProposals = it }
            .onFailure { reactionStatus = "Could not load prepared reaction proposals." }
        healthSnapshot = healthTracker.snapshot()
        mcpDiagnostics = mcpHost?.diagnostics()
        loading = false
    }

    LaunchedEffect(inboxService, outboundAuditStore, mcpHost, manualSendConfirmationService, emojiReactionProposalService) {
        while (true) {
            refresh()
            delay(2_500)
        }
    }

    val selectedItem = inboxItems.firstOrNull { it.id == selectedId }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Sphinx", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                    Text("Personal communication inbox", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("READ-ONLY MVP", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    OutlinedButton(onClick = { scope.launch { refresh() } }) { Text("Refresh") }
                }
            }

            runtimeStatus?.let {
                CopyableMessage(
                    text = it,
                    onCopy = copyMessage,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            ConnectorHealthLine(
                snapshot = healthSnapshot,
                inboxItemCount = inboxItems.size,
                onCopy = copyMessage,
            )
            LocalMcpHostStatusLine(
                host = mcpHost,
                diagnostics = mcpDiagnostics,
                onCopy = copyMessage,
            )
            OutboundDenialNotificationPanel(
                notifications = outboundNotifications,
                errorMessage = notificationError,
                onMarkRead = { id ->
                    scope.launch {
                        outboundAuditStore.markNotificationRead(id)
                        refresh()
                    }
                },
                onCopy = copyMessage,
            )
            ManualSendProposalPanel(
                proposals = manualSendProposals,
                canConfirm = sendMessagesSupported,
                statusMessage = manualSendStatus,
                onCopy = copyMessage,
                onConfirm = { confirmationId ->
                    scope.launch {
                        val service = manualSendConfirmationService
                        if (service != null) {
                            manualSendStatus = try {
                                when (val result = service.confirmFromOperatorUi(confirmationId)) {
                                    is ManualSendConfirmationResult.Sent -> "Message sent."
                                    is ManualSendConfirmationResult.Failed -> when (result.error) {
                                        is dev.mariusz.sphinx.domain.ConnectorError.OutboundDenied ->
                                            "Send blocked by outbound policy."
                                        is dev.mariusz.sphinx.domain.ConnectorError.UnsupportedCapability ->
                                            "Sending is unavailable until Slack send support is validated."
                                        else -> "Send failed. Review the outbound audit status before retrying."
                                    }
                                    is ManualSendConfirmationResult.Rejected ->
                                        "Proposal expired or was already consumed."
                                }
                            } catch (_: Exception) {
                                "The send outcome could not be confirmed. Check Slack and the audit log; do not retry automatically."
                            }
                            refresh()
                        }
                    }
                },
                onCancel = { confirmationId ->
                    scope.launch {
                        manualSendStatus = if (manualSendConfirmationService?.cancelFromOperatorUi(confirmationId) == true) {
                            "Prepared message cancelled."
                        } else {
                            "Proposal expired or was already consumed."
                        }
                        refresh()
                    }
                },
            )
            EmojiReactionProposalPanel(
                proposals = reactionProposals,
                statusMessage = reactionStatus,
                onCopy = copyMessage,
                onConfirm = { workspaceId, requestId ->
                    scope.launch {
                        reactionStatus = try {
                            when (val proposal = emojiReactionProposalService?.confirmFromOperatorUi(workspaceId, requestId)) {
                                null -> "Reaction proposal no longer exists."
                                else -> when (proposal.status) {
                                    EmojiReactionProposalStatus.CONSUMED -> {
                                        val outcome = proposal.outcome
                                        when {
                                            outcome == null -> "Reaction operation consumed; outcome is unconfirmed (${proposal.failureCode ?: "UNKNOWN"}). Do not retry automatically."
                                            !outcome.changed -> "Reaction was already in the requested state; no Slack change was needed."
                                            else -> "Slack reaction ${outcome.postActionState} successfully."
                                        }
                                    }
                                    EmojiReactionProposalStatus.DENIED ->
                                        "Reaction blocked by outbound policy: ${proposal.denialReason ?: "OUTBOUND_DENIED"}."
                                    EmojiReactionProposalStatus.EXPIRED ->
                                        "Reaction proposal expired before confirmation."
                                    EmojiReactionProposalStatus.CONFIRMING ->
                                        "Reaction confirmation is already in progress or its outcome is unknown. Do not retry."
                                    EmojiReactionProposalStatus.PENDING_REVIEW ->
                                        "Reaction proposal remains pending review."
                                }
                            }
                        } catch (_: Exception) {
                            "Reaction outcome could not be confirmed. Check Slack and the local proposal status; do not retry automatically."
                        }
                        refresh()
                    }
                },
                onCancel = { workspaceId, requestId ->
                    scope.launch {
                        reactionStatus = when (
                            emojiReactionProposalService?.cancelFromOperatorUi(workspaceId, requestId)?.status
                        ) {
                            EmojiReactionProposalStatus.DENIED -> "Reaction proposal cancelled."
                            EmojiReactionProposalStatus.EXPIRED -> "Reaction proposal had already expired."
                            EmojiReactionProposalStatus.CONFIRMING,
                            EmojiReactionProposalStatus.CONSUMED -> "Reaction was already claimed; it cannot be cancelled or retried."
                            EmojiReactionProposalStatus.PENDING_REVIEW -> "Reaction proposal remains pending review."
                            null -> "Reaction proposal no longer exists."
                        }
                        refresh()
                    }
                },
            )
            errorMessage?.let { message ->
                CopyableMessage(text = message, onCopy = copyMessage, color = MaterialTheme.colorScheme.error)
            }

            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Surface(
                    modifier = Modifier.width(360.dp).fillMaxHeight(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                ) {
                    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Inbox", style = MaterialTheme.typography.titleMedium)
                            Text("${inboxItems.size}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider()
                        when {
                            loading -> Text("Loading…", modifier = Modifier.padding(12.dp))
                            inboxItems.isEmpty() -> Text(
                                when (healthSnapshot.state) {
                                    ConnectorHealthState.NOT_CONFIGURED -> "No messages yet. Configure the Slack collector to start collecting."
                                    ConnectorHealthState.CONNECTING -> "Inbox is empty. Slack collector is starting."
                                    ConnectorHealthState.SCANNING -> "Inbox is empty. Slack collector is checking for messages."
                                    ConnectorHealthState.CONNECTED -> "No messages yet. Slack is connected and the Inbox is empty."
                                    ConnectorHealthState.DEGRADED -> "Inbox is empty. The last Slack scan failed; check collector status above."
                                    ConnectorHealthState.STOPPED -> "No messages yet. Slack collector is stopped."
                                },
                                modifier = Modifier.padding(12.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                items(inboxItems, key = { it.id.value }) { item ->
                                    InboxRow(
                                        item = item,
                                        selected = item.id == selectedId,
                                        onClick = {
                                            selectedId = item.id
                                            suggestedReply = item.suggestedReply.orEmpty()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                Surface(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f),
                ) {
                    if (selectedItem == null) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(28.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("Nothing selected", style = MaterialTheme.typography.titleLarge)
                            Text("New Slack conversations will appear in the inbox.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                selectedItem.message.sender.displayName,
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                selectedItem.message.conversation.name ?: selectedItem.message.conversation.kind.name,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            HorizontalDivider()
                            Text(selectedItem.message.text, style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.height(8.dp))
                            Text("Suggested reply", style = MaterialTheme.typography.titleMedium)
                            OutlinedTextField(
                                value = suggestedReply,
                                onValueChange = { suggestedReply = it },
                                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                                minLines = 3,
                                placeholder = { Text("A draft will appear here when configured.") },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = suggestedReply.isNotBlank(),
                                    onClick = {
                                        scope.launch {
                                            inboxService.saveSuggestedReply(selectedItem.id, suggestedReply)
                                            refresh()
                                        }
                                    },
                                ) { Text("Save draft") }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            inboxService.updateStatus(selectedItem.id, InboxStatus.NEEDS_REPLY)
                                            refresh()
                                        }
                                    },
                                ) { Text("Needs reply") }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            inboxService.updateStatus(selectedItem.id, InboxStatus.FYI)
                                            refresh()
                                        }
                                    },
                                ) { Text("FYI") }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            inboxService.updateStatus(selectedItem.id, InboxStatus.IGNORED)
                                            refresh()
                                        }
                                    },
                                ) { Text("Ignore") }
                                if (suggestedReply.isNotBlank()) {
                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                                    StringSelection(suggestedReply),
                                                    null,
                                                )
                                            }.onFailure { errorMessage = it.message ?: "Could not copy draft." }
                                        },
                                    ) { Text("Copy draft") }
                                }
                                selectedItem.message.permalink?.let { permalink ->
                                    OutlinedButton(
                                        onClick = {
                                            runCatching { openInBrowser(permalink) }
                                                .onFailure { errorMessage = it.message ?: "Could not open Slack message." }
                                        },
                                    ) { Text("Open in Slack") }
                                }
                            }
                            Text(
                                "Sphinx does not send messages. Copy or use the draft manually in Slack.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}



internal const val COPYABLE_MESSAGE_BUTTON_TAG = "copyable-message-copy-button"

@Composable
internal fun CopyableMessage(
    text: String,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.error,
    style: TextStyle = MaterialTheme.typography.bodySmall,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        SelectionContainer(modifier = Modifier.weight(1f)) {
            Text(text, color = color, style = style)
        }
        OutlinedButton(
            modifier = Modifier.testTag(COPYABLE_MESSAGE_BUTTON_TAG),
            onClick = { onCopy(text) },
        ) {
            Text("Copy", style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun copyToSystemClipboard(text: String) {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
}

@Composable
private fun OutboundDenialNotificationPanel(
    notifications: List<OutboundDenialNotification>,
    errorMessage: String?,
    onMarkRead: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.24f),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Outbound denials", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    notifications.size.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when {
                errorMessage != null -> CopyableMessage(
                    text = errorMessage,
                    onCopy = onCopy,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelSmall,
                )
                notifications.isEmpty() -> Text(
                    "No pending outbound denials.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 168.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(notifications, key = { it.id }) { notification ->
                        val denialReason = notification.record.reason?.code
                            ?: notification.record.automationDenialReason
                            ?: notification.record.error
                            ?: "OUTBOUND_DENIED"
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    "${notification.record.provider} · ${notification.record.destinationKind} ${notification.record.destinationId}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                )
                                CopyableMessage(
                                    text = denialReason + " · " + notification.createdAt,
                                    onCopy = onCopy,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            OutlinedButton(onClick = { onMarkRead(notification.id) }) {
                                Text("Mark read")
                            }
                        }
                    }
                }
            }
        }
    }
}



internal const val MANUAL_SEND_CONFIRM_BUTTON_TAG = "manual-send-confirm-button"
internal const val MANUAL_SEND_CANCEL_BUTTON_TAG = "manual-send-cancel-button"

@Composable
internal fun ManualSendProposalPanel(
    proposals: List<ManualSendProposal>,
    canConfirm: Boolean,
    statusMessage: String?,
    onCopy: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    if (proposals.isEmpty() && statusMessage == null) return
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Prepared messages — operator review", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (!canConfirm) {
                Text(
                    "Sending is disabled. Slack SEND_MESSAGES remains unavailable until the real composer and send interaction are validated.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            statusMessage?.let {
                CopyableMessage(
                    text = it,
                    onCopy = onCopy,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            if (proposals.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(proposals, key = { it.confirmationId }) { proposal ->
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(proposal.destinationLabel, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(proposal.destinationAddress, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            proposal.threadRootMessageId?.let { rootTimestamp ->
                                Text(
                                    "Reply in thread — root timestamp: $rootTimestamp",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text("Exact message body", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                            Text(proposal.body, style = MaterialTheme.typography.bodyMedium)
                            Text("Expires: ${proposal.expiresAt}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    modifier = Modifier.testTag(MANUAL_SEND_CONFIRM_BUTTON_TAG),
                                    enabled = canConfirm,
                                    onClick = { onConfirm(proposal.confirmationId) },
                                ) { Text("Confirm send") }
                                OutlinedButton(
                                    modifier = Modifier.testTag(MANUAL_SEND_CANCEL_BUTTON_TAG),
                                    onClick = { onCancel(proposal.confirmationId) },
                                ) {
                                    Text("Cancel")
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

internal const val EMOJI_REACTION_CONFIRM_BUTTON_TAG = "emoji-reaction-confirm-button"
internal const val EMOJI_REACTION_CANCEL_BUTTON_TAG = "emoji-reaction-cancel-button"

@Composable
internal fun EmojiReactionProposalPanel(
    proposals: List<EmojiReactionProposal>,
    statusMessage: String?,
    onCopy: (String) -> Unit,
    onConfirm: (workspaceId: String, requestId: String) -> Unit,
    onCancel: (workspaceId: String, requestId: String) -> Unit,
) {
    if (proposals.isEmpty() && statusMessage == null) return
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Prepared Slack reactions — operator review", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            statusMessage?.let {
                CopyableMessage(
                    text = it,
                    onCopy = onCopy,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            if (proposals.isEmpty()) {
                Text("No pending reaction approvals.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(proposals, key = { "${it.message.conversation.workspace.id.value}:${it.requestId}" }) { proposal ->
                        val conversation = proposal.message.conversation
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "Slack · workspace ${conversation.workspace.id.value}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "${conversation.kind.name} · conversation ${conversation.id.value} · message ${proposal.message.id.value}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "${proposal.action.name} reaction :${proposal.emoji}:",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                "Prepared: ${proposal.preparedAt} · expires: ${proposal.expiresAt}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            when (proposal.status) {
                                EmojiReactionProposalStatus.PENDING_REVIEW -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        modifier = Modifier.testTag(EMOJI_REACTION_CONFIRM_BUTTON_TAG),
                                        onClick = {
                                            onConfirm(conversation.workspace.id.value, proposal.requestId)
                                        },
                                    ) { Text("Confirm reaction") }
                                    OutlinedButton(
                                        modifier = Modifier.testTag(EMOJI_REACTION_CANCEL_BUTTON_TAG),
                                        onClick = {
                                            onCancel(conversation.workspace.id.value, proposal.requestId)
                                        },
                                    ) { Text("Cancel") }
                                }
                                EmojiReactionProposalStatus.CONFIRMING -> Text(
                                    "Confirmation was claimed. The outcome may be unknown; do not retry this request.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                else -> Text(
                                    "Status: ${proposal.status.name}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalMcpHostStatusLine(
    host: LocalMcpHost?,
    diagnostics: McpHostDiagnostics?,
    onCopy: (String) -> Unit,
) {
    val status = when {
        host == null -> "Local MCP is unavailable in this runtime."
        diagnostics == null -> "Local MCP: starting."
        else -> buildString {
            append("Local MCP: ${diagnostics.state.name}")
            append(" · ${diagnostics.endpointUrl ?: "not listening"}")
            append(" · sessions ${diagnostics.activeSessions}/${diagnostics.maxSessions}")
            diagnostics.lastFailureCode?.let { append(" · host error: $it") }
            if (diagnostics.providers.isNotEmpty()) {
                append(" · providers: ")
                append(
                    diagnostics.providers.take(4).joinToString { provider ->
                        buildString {
                            append(provider.providerId)
                            append("=")
                            append(provider.state.name)
                            provider.lastFailureCode?.let { append("($it)") }
                        }
                    },
                )
                if (diagnostics.providers.size > 4) {
                    append(" +${diagnostics.providers.size - 4} more")
                }
            }
        }
    }
    CopyableMessage(
        text = status,
        onCopy = onCopy,
        style = MaterialTheme.typography.labelSmall,
        color = if (diagnostics?.state == dev.mariusz.sphinx.mcp.McpHostState.FAILED) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}

@Composable
private fun ConnectorHealthLine(
    snapshot: ConnectorHealthSnapshot,
    inboxItemCount: Int,
    onCopy: (String) -> Unit,
) {
    val stateLabel = when (snapshot.state) {
        ConnectorHealthState.NOT_CONFIGURED -> "not configured"
        ConnectorHealthState.CONNECTING -> "connecting"
        ConnectorHealthState.SCANNING -> "scanning"
        ConnectorHealthState.CONNECTED -> if (inboxItemCount == 0) "connected · Inbox empty" else "connected"
        ConnectorHealthState.DEGRADED -> "degraded · last scan failed"
        ConnectorHealthState.STOPPED -> "stopped"
    }
    val lastSuccess = snapshot.lastSuccessfulScanAt?.toString() ?: "never"
    val cursor = snapshot.lastCursorPersistedAt?.toString() ?: "not advanced"
    val error = snapshot.lastErrorCode?.let { " · error: $it" }.orEmpty()
    CopyableMessage(
        text = "Slack collector: $stateLabel · last successful scan: $lastSuccess · cursor persisted: $cursor$error",
        onCopy = onCopy,
        style = MaterialTheme.typography.labelSmall,
        color = if (snapshot.state == ConnectorHealthState.DEGRADED) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}

@Composable
private fun InboxRow(
    item: InboxItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(item.message.sender.displayName, fontWeight = FontWeight.Medium)
                Text(item.status.name, style = MaterialTheme.typography.labelSmall)
            }
            Text(
                item.message.conversation.name ?: item.message.conversation.kind.name,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(item.message.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun openInBrowser(url: String) {
    val uri = URI(url)
    require(uri.scheme.equals("https", ignoreCase = true)) { "Only HTTPS message links can be opened." }
    check(Desktop.isDesktopSupported()) { "Desktop browser integration is unavailable." }
    Desktop.getDesktop().browse(uri)
}
