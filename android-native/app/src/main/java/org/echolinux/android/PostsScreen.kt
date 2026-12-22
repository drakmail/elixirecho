package org.echolinux.android

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class PostCategoryMeta(
    val key: String,
    val emoji: String,
    @param:StringRes val labelRes: Int,
    val color: Color,
)

internal data class PostTakeMeta(
    val key: String,
    val emoji: String,
    @param:StringRes val labelRes: Int,
)

internal data class PostReasonMeta(val key: String, @param:StringRes val labelRes: Int)

internal val postCategories =
    listOf(
        PostCategoryMeta("news", "📰", R.string.post_cat_news, Color(0xff3b82f6)),
        PostCategoryMeta("opinion", "💬", R.string.post_cat_opinion, Color(0xff8b5cf6)),
        PostCategoryMeta("humour", "😄", R.string.post_cat_humour, Color(0xfff59e0b)),
        PostCategoryMeta("photo", "📷", R.string.post_cat_photo, Color(0xffec4899)),
        PostCategoryMeta("question", "❓", R.string.post_cat_question, Color(0xff14b8a6)),
        PostCategoryMeta("good", "🎉", R.string.post_cat_good, Color(0xff22c55e)),
        PostCategoryMeta("help", "🤝", R.string.post_cat_help, Color(0xfff97316)),
    )

internal val postTakes =
    listOf(
        PostTakeMeta("insightful", "💡", R.string.post_take_insightful),
        PostTakeMeta("funny", "😄", R.string.post_take_funny),
        PostTakeMeta("touching", "💛", R.string.post_take_touching),
        PostTakeMeta("useful", "🧰", R.string.post_take_useful),
        PostTakeMeta("aggressive", "😠", R.string.post_take_aggressive),
        PostTakeMeta("dubious", "🤨", R.string.post_take_dubious),
    )

internal val postReportReasons =
    listOf(
        PostReasonMeta("minors", R.string.post_reason_minors),
        PostReasonMeta("prostitution", R.string.post_reason_prostitution),
        PostReasonMeta("weapons", R.string.post_reason_weapons),
        PostReasonMeta("fraud", R.string.post_reason_fraud),
        PostReasonMeta("harassment", R.string.post_reason_harassment),
        PostReasonMeta("spam", R.string.post_reason_spam),
        PostReasonMeta("other", R.string.post_reason_other),
    )

private fun categoryMeta(key: String) =
    postCategories.firstOrNull { it.key == key } ?: postCategories.first()

private fun takeMeta(key: String) = postTakes.firstOrNull { it.key == key }

private fun reasonMeta(key: String) =
    postReportReasons.firstOrNull { it.key == key } ?: postReportReasons.last()

@Composable
internal fun PostsScreen(
    vm: EchoModel,
    s: Screen,
    nav: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val writableGroups =
        remember(s.chats) { s.chats.filter { it.group && it.active && it.ready && !it.blocked } }
    val visiblePosts =
        remember(s.posts, s.hiddenCategories) {
            s.posts.filterNot { it.category in s.hiddenCategories }
        }
    var composeOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var menuPost by remember { mutableStateOf<PostView?>(null) }
    var repliesTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var reportPost by remember { mutableStateOf<PostView?>(null) }
    var sharePost by remember { mutableStateOf<PostView?>(null) }
    var deleteTarget by remember { mutableStateOf<Pair<PostView, String?>?>(null) }

    LaunchedEffect(s.posts.size, s.newPosts) {
        if (s.newPosts) vm.markPostsSeen()
    }

    fun openCompose() {
        if (writableGroups.isNotEmpty()) composeOpen = true else nav("create")
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 14.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.posts_title),
                    Modifier.weight(1f),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Black,
                )
                ActionIcon(Icons.Default.Tune, stringResource(R.string.posts_feed_settings)) {
                    settingsOpen = true
                }
                ActionIcon(Icons.Default.Edit, stringResource(R.string.posts_new)) {
                    openCompose()
                }
            }
            if (s.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "header") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Note(stringResource(R.string.posts_subtitle))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(postCategories, key = { it.key }) { cat ->
                                val shown = cat.key !in s.hiddenCategories
                                FilterChip(
                                    selected = shown,
                                    onClick = { vm.postFilter("postsHiddenTypes", cat.key, shown) },
                                    label = {
                                        Text("${cat.emoji} ${stringResource(cat.labelRes)}", fontSize = 13.sp)
                                    },
                                )
                            }
                        }
                        if (writableGroups.isNotEmpty()) {
                            Surface(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(22.dp))
                                    .clickable { openCompose() },
                                color = colors.surface,
                                shape = RoundedCornerShape(22.dp),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Avatar(s.name, s.name, false, 38)
                                    Text(
                                        stringResource(
                                            R.string.posts_whats_new,
                                            s.name.substringBefore(' '),
                                        ),
                                        Modifier.weight(1f),
                                        color = colors.onSurfaceVariant,
                                        fontSize = 16.sp,
                                    )
                                    Icon(Icons.Default.ChevronRight, null, tint = colors.outline)
                                }
                            }
                        }
                    }
                }
                if (visiblePosts.isEmpty()) {
                    item(key = "empty") {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                Icons.Default.DynamicFeed,
                                null,
                                Modifier.size(48.dp),
                                tint = colors.primary,
                            )
                            Text(
                                stringResource(
                                    if (s.posts.isNotEmpty()) R.string.posts_empty_filtered
                                    else R.string.posts_empty_title
                                ),
                                fontWeight = FontWeight.Bold,
                                fontSize = 19.sp,
                                textAlign = TextAlign.Center,
                            )
                            Note(
                                stringResource(
                                    if (s.posts.isNotEmpty()) R.string.posts_empty_filtered_body
                                    else R.string.posts_empty_body
                                ),
                                Modifier.padding(horizontal = 12.dp),
                            )
                            if (writableGroups.isEmpty()) {
                                Primary(stringResource(R.string.posts_create_group)) {
                                    nav("create")
                                }
                            }
                        }
                    }
                } else {
                    items(visiblePosts, key = { "${it.chatId}:${it.uid}" }) { post ->
                        PostCardItem(
                            post = post,
                            onOpenChat = { nav("chat/${post.chatId}") },
                            onMenu = { menuPost = post },
                            onTake = { word -> vm.postAction(post.chatId, post.uid, "post-take", word) },
                            onReplies = { repliesTarget = post.chatId to post.uid },
                            onShare = { sharePost = post },
                            onViewPhoto = { vm.downloadPostPhoto(post.chatId, post.uid) },
                            onDelete = { deleteTarget = post to null },
                            onDismissReports = {
                                vm.postAction(post.chatId, post.uid, "dismissReports")
                            },
                        )
                    }
                }
            }
        }
    }

    if (composeOpen) {
        ComposePostDialog(
            groups = writableGroups,
            emoji = vm.emoji,
            busy = s.busy,
            onDismiss = { composeOpen = false },
            onPublish = { chatId, text, category, shareable, photoUri ->
                vm.publishPost(chatId, text, category, shareable, photoUri) { ok ->
                    if (ok) composeOpen = false
                }
            },
        )
    }

    repliesTarget?.let { (chatId, uid) ->
        val post = s.posts.firstOrNull { it.chatId == chatId && it.uid == uid }
        if (post == null) repliesTarget = null
        else {
            PostRepliesDialog(
                post = post,
                onDismiss = { repliesTarget = null },
                onReply = { replyText -> vm.postAction(post.chatId, post.uid, "post-reply", replyText) },
                onDeleteReply = { replyId -> deleteTarget = post to replyId },
            )
        }
    }

    menuPost?.let { post ->
        AlertDialog(
            onDismissRequest = { menuPost = null },
            title = { Text(stringResource(R.string.posts_actions)) },
            text = {
                Column {
                    Option(Icons.AutoMirrored.Filled.Reply, stringResource(R.string.reply)) {
                        menuPost = null
                        repliesTarget = post.chatId to post.uid
                    }
                    if (post.canShare) {
                        Option(Icons.Default.Share, stringResource(R.string.posts_share)) {
                            menuPost = null
                            sharePost = post
                        }
                    }
                    Option(Icons.Default.VisibilityOff, stringResource(R.string.posts_hide_post)) {
                        vm.postAction(post.chatId, post.uid, "hide")
                        menuPost = null
                    }
                    if (!post.mine) {
                        Option(
                            Icons.Default.NotificationsOff,
                            stringResource(R.string.posts_hide_author, post.sender),
                        ) {
                            vm.postFilter("postsMuted", post.author, true, post.chatId)
                            menuPost = null
                        }
                    }
                    if (!post.mine && !post.admin) {
                        Option(Icons.Default.Report, stringResource(R.string.posts_report_admin)) {
                            menuPost = null
                            reportPost = post
                        }
                    }
                    if (post.mine || post.admin) {
                        Option(Icons.Default.Delete, stringResource(R.string.delete), danger = true) {
                            menuPost = null
                            deleteTarget = post to null
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { menuPost = null }) { Text(stringResource(R.string.close)) }
            },
        )
    }

    reportPost?.let { post ->
        var selectedReason by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { reportPost = null },
            title = { Text(stringResource(R.string.posts_report_admin)) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Note(stringResource(R.string.posts_report_note))
                    for (item in postReportReasons) {
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { selectedReason = item.key }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selectedReason == item.key, null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(item.labelRes), fontSize = 15.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedReason.isNotEmpty(),
                    onClick = {
                        vm.postAction(post.chatId, post.uid, "post-report", selectedReason)
                        reportPost = null
                    },
                ) {
                    Text(stringResource(R.string.posts_report))
                }
            },
            dismissButton = {
                TextButton(onClick = { reportPost = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    sharePost?.let { post ->
        val choices = writableGroups.filter { it.id != post.chatId }
        AlertDialog(
            onDismissRequest = { sharePost = null },
            title = { Text(stringResource(R.string.posts_share_with_group)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Note(stringResource(R.string.posts_share_note))
                    if (choices.isEmpty()) {
                        Note(stringResource(R.string.posts_no_other_groups))
                    } else {
                        for (g in choices) {
                            Option(Icons.Default.Groups, g.displayTitle()) {
                                vm.sharePost(post.chatId, post.uid, g.id)
                                sharePost = null
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { sharePost = null }) { Text(stringResource(R.string.close)) }
            },
        )
    }

    deleteTarget?.let { (post, replyId) ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = {
                Text(
                    stringResource(
                        if (replyId != null) R.string.posts_delete_reply_title
                        else R.string.posts_delete_post_title
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.postAction(post.chatId, post.uid, "post-del", replyId)
                        deleteTarget = null
                    }
                ) {
                    Text(stringResource(R.string.delete_for_everyone), color = colors.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (settingsOpen) {
        AlertDialog(
            onDismissRequest = { settingsOpen = false },
            title = { Text(stringResource(R.string.posts_feed_settings)) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Note(stringResource(R.string.posts_30_day_note))
                    Text(
                        stringResource(R.string.posts_hidden_authors),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                    )
                    if (s.mutedAuthors.isEmpty()) {
                        Note(stringResource(R.string.posts_no_hidden_authors))
                    } else {
                        for (muted in s.mutedAuthors) {
                            Option(Icons.Default.Visibility, muted.name, muted.groupName) {
                                vm.postFilter("postsMuted", muted.person, false, muted.chatId)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { settingsOpen = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}

@Composable
private fun PostCardItem(
    post: PostView,
    onOpenChat: () -> Unit,
    onMenu: () -> Unit,
    onTake: (String?) -> Unit,
    onReplies: () -> Unit,
    onShare: () -> Unit,
    onViewPhoto: () -> Unit,
    onDelete: () -> Unit,
    onDismissReports: () -> Unit,
) {
    var unfolded by remember(post.uid) { mutableStateOf(false) }
    var choosingTake by remember(post.uid) { mutableStateOf(false) }
    val isFolded = post.folded.isNotEmpty() && !unfolded && post.reports.isEmpty()
    val cat = categoryMeta(post.category)
    val thumbBitmap = remember(post.thumb) {
        if (post.thumb.isNotEmpty()) decodeDataUri(post.thumb)?.asImageBitmap() else null
    }

    Surface(
        Modifier.fillMaxWidth(),
        color = colors.surface,
        shape = RoundedCornerShape(22.dp),
        tonalElevation = 1.dp,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (isFolded) {
                val foldedTake = takeMeta(post.folded)
                Option(
                    Icons.Default.Visibility,
                    stringResource(
                        R.string.posts_marked_as,
                        foldedTake?.let { stringResource(it.labelRes) } ?: post.folded,
                    ),
                    stringResource(R.string.posts_show_post),
                ) {
                    unfolded = true
                }
            } else {
                if (post.reports.isNotEmpty()) {
                    Surface(
                        Modifier.fillMaxWidth(),
                        color = colors.errorContainer,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Column(
                            Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                stringResource(R.string.posts_reports_header),
                                color = colors.onErrorContainer,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                            )
                            for (rep in post.reports) {
                                Text(
                                    "${rep.name} · ${stringResource(reasonMeta(rep.reason).labelRes)}",
                                    color = colors.onErrorContainer,
                                    fontSize = 14.sp,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = onDelete,
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.buttonColors(containerColor = colors.error),
                                ) {
                                    Text(stringResource(R.string.delete))
                                }
                                OutlinedButton(
                                    onClick = onDismissReports,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(stringResource(R.string.posts_dismiss_reports))
                                }
                            }
                        }
                    }
                }
                if (post.sharedFrom.isNotEmpty()) {
                    Note(stringResource(R.string.posts_shared_by, post.sender, post.sharedFrom))
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Avatar(post.sender, post.author, false, 40)
                    Column(Modifier.weight(1f).clickable(onClick = onOpenChat)) {
                        Text(
                            post.sender,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Note("${post.groupName} · ${clockText(post.time, true)}")
                    }
                    Surface(
                        color = cat.color.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            "${cat.emoji} ${stringResource(cat.labelRes)}",
                            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            color = cat.color,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    ActionIcon(Icons.Default.MoreVert, stringResource(R.string.posts_actions), action = onMenu)
                }
                if (post.text.isNotEmpty()) {
                    Text(post.text, fontSize = 16.sp, lineHeight = 22.sp)
                }
                if (thumbBitmap != null) {
                    Image(
                        thumbBitmap,
                        stringResource(R.string.photo),
                        Modifier.fillMaxWidth()
                            .heightIn(max = 280.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(onClick = onViewPhoto),
                        contentScale = ContentScale.Fit,
                    )
                }
                if (post.file != null) {
                    OutlinedButton(onClick = onViewPhoto, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Image, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.view_photo))
                    }
                }
                if (post.pending || post.failed) {
                    Note(
                        stringResource(
                            if (post.failed) R.string.posts_not_delivered else R.string.posts_sending
                        )
                    )
                }
                for (take in post.takes) {
                    val meta = takeMeta(take.word) ?: continue
                    val who = if (take.mine) stringResource(R.string.you) else take.name
                    Note("${meta.emoji} ${stringResource(meta.labelRes)} · $who")
                }
                if (choosingTake) {
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (meta in postTakes) {
                            val selected = post.ownTake == meta.key
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    choosingTake = false
                                    onTake(if (selected) null else meta.key)
                                },
                                label = { Text("${meta.emoji} ${stringResource(meta.labelRes)}") },
                            )
                        }
                    }
                }
                if (post.replies.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (reply in post.replies.takeLast(3)) {
                            Surface(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(onClick = onReplies),
                                color = colors.surfaceVariant,
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(
                                        reply.sender,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp,
                                    )
                                    Text(
                                        reply.text,
                                        fontSize = 14.sp,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!post.mine) {
                        val ownMeta = takeMeta(post.ownTake)
                        TextButton(
                            onClick = { choosingTake = !choosingTake },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                "${ownMeta?.emoji ?: "💭"} ${stringResource(R.string.posts_opinion)}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    TextButton(onClick = onReplies, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.ChatBubbleOutline, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "${stringResource(R.string.posts_replies)} · ${post.replies.size}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (post.canShare) {
                        TextButton(onClick = onShare, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Share, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(R.string.posts_share),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposePostDialog(
    groups: List<ChatView>,
    emoji: EmojiIndex,
    busy: Boolean,
    onDismiss: () -> Unit,
    onPublish: (chatId: String, text: String, category: String, shareable: Boolean, photo: Uri?) -> Unit,
) {
    var field by remember { mutableStateOf(TextFieldValue("")) }
    var emojiDismissed by remember { mutableStateOf(false) }
    var category by remember { mutableStateOf("news") }
    var shareable by remember { mutableStateOf(false) }
    var destination by remember(groups) { mutableStateOf(groups.firstOrNull()?.id.orEmpty()) }
    var groupMenu by remember { mutableStateOf(false) }
    var photoUri by remember { mutableStateOf<Uri?>(null) }

    val pickPhoto =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val valid = uri?.takeIf { it.scheme == "content" }
            if (valid != null) {
                photoUri = valid
                if (field.text.isBlank()) category = "photo"
            }
        }

    val emojiMatch =
        remember(field, emojiDismissed) {
            if (!emojiDismissed && field.selection.collapsed)
                emoji.suggest(field.text, field.selection.start)
            else null
        }

    val selectedGroup = groups.firstOrNull { it.id == destination }
    val canPublish =
        !busy &&
            selectedGroup != null &&
            (field.text.trim().isNotEmpty() || photoUri != null) &&
            field.text.length <= 4000

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.posts_new)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (emojiMatch != null) {
                    EmojiSuggestionsBar(
                        match = emojiMatch,
                        onSelect = { idx ->
                            field = applyEmojiCompletion(field, emojiMatch, idx)
                        },
                        onDismiss = { emojiDismissed = true },
                    )
                }
                OutlinedTextField(
                    value = field,
                    onValueChange = { incoming ->
                        val capped =
                            if (incoming.text.length > 4000)
                                incoming.copy(
                                    text = incoming.text.take(4000),
                                    selection = TextRange(minOf(incoming.selection.start, 4000)),
                                )
                            else incoming
                        if (emojiDismissed && capped.text.length > field.text.length) {
                            val diff =
                                capped.text.substring(
                                    maxOf(0, capped.selection.start - (capped.text.length - field.text.length)),
                                    capped.selection.start,
                                )
                            if (':' in diff) emojiDismissed = false
                        }
                        val auto =
                            if (!emojiDismissed) tryAutoSubstituteEmoji(field, capped, emoji) else null
                        field = auto ?: capped
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                    label = { Text(stringResource(R.string.posts_write_placeholder)) },
                    maxLines = 6,
                    shape = RoundedCornerShape(17.dp),
                )
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (cat in postCategories) {
                        FilterChip(
                            selected = category == cat.key,
                            onClick = { category = cat.key },
                            label = {
                                Text("${cat.emoji} ${stringResource(cat.labelRes)}", fontSize = 13.sp)
                            },
                        )
                    }
                }
                if (photoUri != null) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceVariant)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.Image, null, tint = colors.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.photo), Modifier.weight(1f))
                        IconButton(onClick = { photoUri = null }) {
                            Icon(Icons.Default.Close, stringResource(R.string.posts_remove_photo))
                        }
                    }
                } else {
                    OutlinedButton(
                        onClick = { pickPhoto.launch(arrayOf("image/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Image, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.posts_add_photo))
                    }
                }
                Box {
                    OutlinedButton(
                        onClick = { groupMenu = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Groups, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            selectedGroup?.displayTitle() ?: stringResource(R.string.chat_type_group),
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(Icons.Default.ArrowDropDown, null)
                    }
                    DropdownMenu(groupMenu, { groupMenu = false }) {
                        for (g in groups) {
                            DropdownMenuItem(
                                { Text(g.displayTitle()) },
                                {
                                    destination = g.id
                                    groupMenu = false
                                },
                            )
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().clickable { shareable = !shareable },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.posts_allow_sharing), Modifier.weight(1f), fontSize = 15.sp)
                    Switch(shareable, { shareable = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canPublish,
                onClick = {
                    onPublish(destination, field.text.trim(), category, shareable, photoUri)
                },
            ) {
                Text(stringResource(if (busy) R.string.posts_uploading else R.string.posts_publish))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun PostRepliesDialog(
    post: PostView,
    onDismiss: () -> Unit,
    onReply: (String) -> Unit,
    onDeleteReply: (String) -> Unit,
) {
    var replyText by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.posts_replies)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (post.text.isNotEmpty()) {
                    Text(
                        post.text,
                        color = colors.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 14.sp,
                    )
                }
                for (reply in post.replies) {
                    Surface(
                        Modifier.fillMaxWidth(),
                        color = colors.surfaceVariant,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    reply.sender,
                                    Modifier.weight(1f),
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                )
                                if (post.admin || reply.mine) {
                                    IconButton(
                                        onClick = { onDeleteReply(reply.id) },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            stringResource(R.string.posts_delete_reply),
                                            Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                            Text(reply.text, fontSize = 15.sp)
                        }
                    }
                }
                Entry(replyText, stringResource(R.string.reply), { replyText = it.take(2000) }, false)
            }
        },
        confirmButton = {
            TextButton(
                enabled = replyText.trim().isNotEmpty(),
                onClick = {
                    onReply(replyText.trim())
                    replyText = ""
                },
            ) {
                Text(stringResource(R.string.send))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}
