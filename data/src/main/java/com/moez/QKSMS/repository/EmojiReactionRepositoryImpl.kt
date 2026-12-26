/*
 * Copyright (C) 2025
 *
 * This file is part of QUIK.
 *
 * QUIK is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QUIK is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QUIK.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.repository

import android.content.Context
import com.squareup.moshi.Moshi
import dev.octoshrimpy.quik.manager.KeyManager
import dev.octoshrimpy.quik.model.Conversation
import dev.octoshrimpy.quik.model.EmojiReaction
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.util.EmojiPatternStrings
import dev.octoshrimpy.quik.util.Preferences
import io.realm.Realm
import io.realm.Sort
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject

class EmojiReactionRepositoryImpl @Inject constructor(
    private val context: Context,
    private val keyManager: KeyManager,
    private val moshi: Moshi,
    private val prefs: Preferences,
) : EmojiReactionRepository {
    companion object {
        // Invisible delimiters used by the Google Messages reaction wire format
        private const val HAIR = "\u200a"  // hair space, wraps the message parts
        private const val ZWSP = "\u200b"  // zero-width space, wraps the emoji when reacting
        private const val ZWNJ = "\u200c"  // zero-width non-joiner, wraps the emoji when un-reacting

        /**
         * How many recent messages a text-matched reaction scans before giving up.
         * It is highly unlikely that someone would react to a text over 500 messages away
         * so we can set this limit.
         */
        private const val MAX_TEXT_MATCH_CANDIDATES = 500L

        /** Give a bit of slack for messages potentially being in the wrong order */
        private const val MESSAGE_DATE_TOLERANCE_MS = 60_000L
        private const val MESSAGE_TRUNCATION_DELIMITER = "\u2026"
        private const val GOOGLE_MESSAGE_REACTION_REGEX =
            "(?s)^\u200a[^\u200b\u200a]*\u200b([^\u200b]*)\u200b[^\u200b\u200a]*\u200a(.*)\u200a[^\u200b\u200a]*\u200a\\Z"
        private const val GOOGLE_MESSAGE_REACTION_REMOVAL_REGEX =
            "(?s)^\u200a[^\u200c\u200a]*\u200c([^\u200c]*)\u200c[^\u200c\u200a]*\u200a(.*)\u200a[^\u200c\u200a]*\u200a\\Z"
        // Some carriers strip the invisible delimiters, leaving Google Messages' reaction as
        // its visible SMS fallback: `😂 to “message”`.
        private const val PLAIN_GOOGLE_MESSAGE_REACTION_REGEX =
            "^(?s)(?:Reacted\\s+)?([^\\p{L}\\p{N}\\s]{1,12})\\s+to\\s+“(.+?)”\\s*$"
        // Google Messages has no quoted text to fall back on for media, so it sends
        // `😂 to an image` / `Removed ❗ from an image` instead.
        private const val PLAIN_GOOGLE_MEDIA_REACTION_REGEX =
            "^(?s)(?:Reacted\\s+)?([^\\p{L}\\p{N}\\s]{1,12})\\s+to\\s+(?:an?\\s+)?" +
                    "(image|photo|picture|gif|sticker|video|audio|voice message|message|media|attachment)\\s*$"
        private const val PLAIN_GOOGLE_MEDIA_REMOVAL_REGEX =
            "^(?s)Removed\\s+([^\\p{L}\\p{N}\\s]{1,12})\\s+from\\s+(?:an?\\s+)?" +
                    "(image|photo|picture|gif|sticker|video|audio|voice message|message|media|attachment)\\s*$"
        // iPhones write attachment tapbacks without quotes: `Laughed at an image`,
        // `Removed a laugh from an image`, `Reacted 😂 to an image`.
        private const val IOS_MEDIA_NOUN =
            "(an image|a photo message|a photo|a picture|a gif|a movie|a video|" +
                    "an audio message|a voice message|a sticker|an attachment)"
    }

    // Locale-tagged pattern/template strings loaded from assets, kept for outgoing generation
    private val patternStringsByLocale = mutableMapOf<String, EmojiPatternStrings>()
    // We use an ordered map to make sure we can test tapback regexes before generic ones
    private val reactionPatterns: LinkedHashMap<Regex, (MatchResult) -> ParsedEmojiReaction?> = linkedMapOf(
        Regex(GOOGLE_MESSAGE_REACTION_REGEX) to { match ->
            ParsedEmojiReaction(
            match.groupValues[1], match.groupValues[2], format = EmojiReaction.FORMAT_GOOGLE
            )
        }
    )
    private val removalPatterns: LinkedHashMap<Regex, (MatchResult) -> ParsedEmojiReaction?> = linkedMapOf(
        Regex(GOOGLE_MESSAGE_REACTION_REMOVAL_REGEX) to { match ->
            ParsedEmojiReaction(
                match.groupValues[1], match.groupValues[2], isRemoval = true,
                format = EmojiReaction.FORMAT_GOOGLE
            )
        }
    )

    init {
        val assetEntries = loadEmojiPatternEntriesFromAssets()
        assetEntries.forEach { (localeTag, strings) ->
            patternStringsByLocale[localeTag] = strings
            try {
                addPatternsForLocaleStrings(localeTag, strings, reactionPatterns, removalPatterns)
            } catch (e: Exception) {
                Timber.w(e, "Failed to load asset patterns for locale: $localeTag")
            }
        }
        addIosAttachmentPatterns()
        // Keep these last so the explicit Google delimiters and locale tapback patterns win first
        reactionPatterns[Regex(PLAIN_GOOGLE_MESSAGE_REACTION_REGEX)] = { match ->
            ParsedEmojiReaction(
                match.groupValues[1], match.groupValues[2], format = EmojiReaction.FORMAT_GOOGLE
            )
        }
        removalPatterns[Regex(PLAIN_GOOGLE_MEDIA_REMOVAL_REGEX, RegexOption.IGNORE_CASE)] = { match ->
            ParsedEmojiReaction(
                match.groupValues[1],
                match.groupValues[2].lowercase(Locale.ROOT),
                isRemoval = true,
                format = EmojiReaction.FORMAT_GOOGLE,
                mediaTarget = normalizeMediaTarget(match.groupValues[2]),
            )
        }
        reactionPatterns[Regex(PLAIN_GOOGLE_MEDIA_REACTION_REGEX, RegexOption.IGNORE_CASE)] = { match ->
            ParsedEmojiReaction(
                match.groupValues[1],
                match.groupValues[2].lowercase(Locale.ROOT),
                format = EmojiReaction.FORMAT_GOOGLE,
                mediaTarget = normalizeMediaTarget(match.groupValues[2]),
            )
        }
        Timber.i("Loaded emoji reaction patterns for locales: ${assetEntries.map { it.first }}")
    }

    private fun normalizeMediaTarget(raw: String): String {
        val label = raw.trim().lowercase(Locale.ROOT)
            .removePrefix("an ")
            .removePrefix("a ")
            .trim()
        return when {
            label.contains("video") || label.contains("movie") -> "video"
            label.contains("audio") || label.contains("voice") -> "audio"
            label in setOf("image", "photo", "photo message", "picture", "gif", "sticker") -> "image"
            else -> "media"
        }
    }

    /**
     * English iOS attachment tapbacks, e.g. `Loved an image` or `Removed a laugh from an image`.
     * Unlike text tapbacks they have no quoted text, so they must be recognized by their full
     * phrase, including the generic `Reacted 😂 to an image` form.
     */
    private fun addIosAttachmentPatterns() {
        val nouns = IOS_MEDIA_NOUN
        listOf(
            "❤️" to "Loved",
            "👍" to "Liked",
            "👎" to "Disliked",
            "😂" to "Laughed at",
            "‼️" to "(?:Emphasized|Emphasised)",
            "❓" to "Questioned",
        ).forEach { (emoji, phrase) ->
            reactionPatterns[Regex("^(?s)$phrase $nouns\\s*\$", RegexOption.IGNORE_CASE)] = { match ->
                ParsedEmojiReaction(
                    emoji,
                    match.groupValues[1].lowercase(Locale.ROOT),
                    format = EmojiReaction.FORMAT_IOS_TAPBACK,
                    mediaTarget = normalizeMediaTarget(match.groupValues[1]),
                )
            }
        }
        listOf(
            "❤️" to "Removed a heart from",
            "👍" to "Removed a like from",
            "👎" to "Removed a dislike from",
            "😂" to "Removed a laugh from",
            "‼️" to "Removed an exclamation(?: mark)? from",
            "❓" to "Removed a question mark from",
        ).forEach { (emoji, phrase) ->
            removalPatterns[Regex("^(?s)$phrase $nouns\\s*\$", RegexOption.IGNORE_CASE)] = { match ->
                ParsedEmojiReaction(
                    emoji,
                    match.groupValues[1].lowercase(Locale.ROOT),
                    isRemoval = true,
                    format = EmojiReaction.FORMAT_IOS_TAPBACK,
                    mediaTarget = normalizeMediaTarget(match.groupValues[1]),
                )
            }
        }
        reactionPatterns[Regex(
            "^(?s)Reacted\\s+([^\\p{L}\\p{N}\\s]{1,12})\\s+to\\s+$nouns\\s*\$",
            RegexOption.IGNORE_CASE,
        )] = { match ->
            ParsedEmojiReaction(
                match.groupValues[1],
                match.groupValues[2].lowercase(Locale.ROOT),
                format = EmojiReaction.FORMAT_IOS_GENERIC,
                mediaTarget = normalizeMediaTarget(match.groupValues[2]),
            )
        }
        removalPatterns[Regex(
            "^(?s)Removed\\s+([^\\p{L}\\p{N}\\s]{1,12})\\s+from\\s+$nouns\\s*\$",
            RegexOption.IGNORE_CASE,
        )] = { match ->
            ParsedEmojiReaction(
                match.groupValues[1],
                match.groupValues[2].lowercase(Locale.ROOT),
                isRemoval = true,
                format = EmojiReaction.FORMAT_IOS_GENERIC,
                mediaTarget = normalizeMediaTarget(match.groupValues[2]),
            )
        }
    }

    private fun addPatternsForLocaleStrings(
        localeTag: String,
        strings: EmojiPatternStrings,
        reactionPatterns: LinkedHashMap<Regex, (MatchResult) -> ParsedEmojiReaction?>,
        removalPatterns: LinkedHashMap<Regex, (MatchResult) -> ParsedEmojiReaction?>
    ) {
        // iOS tapbacks (important to add these before generic emoji patterns as the regexes may overlap)
        listOf(
            Triple("❤️", strings.iosHeartAdded, strings.iosHeartRemoved),
            Triple("👍", strings.iosLikeAdded, strings.iosLikeRemoved),
            Triple("👎", strings.iosDislikeAdded, strings.iosDislikeRemoved),
            Triple("😂", strings.iosLaughAdded, strings.iosLaughRemoved),
            Triple("‼️", strings.iosExclamationAdded, strings.iosExclamationRemoved),
            Triple("❓", strings.iosQuestionMarkAdded, strings.iosQuestionMarkRemoved)
        ).forEach { (emoji, added, removed) ->
            added?.takeIf { it.isNotBlank() }
                ?.let {
                reactionPatterns[Regex(it)] =
                    { match -> ParsedEmojiReaction(emoji, match.groupValues[1], format = EmojiReaction.FORMAT_IOS_TAPBACK) }
            }
            removed?.takeIf { it.isNotBlank() }
                ?.let {
                removalPatterns[Regex(it)] =
                    { match -> ParsedEmojiReaction(emoji, match.groupValues[1], isRemoval = true, format = EmojiReaction.FORMAT_IOS_TAPBACK) }
            }
        }

        // Generic iOS emoji patterns
        strings.iosGenericAdded?.takeIf { it.isNotBlank() }
            ?.let { pattern ->
            reactionPatterns[Regex(pattern)] = { match ->
                // TODO: localize "with a sticker"
                if (match.groupValues.getOrNull(1) == "with a sticker") null
                else ParsedEmojiReaction(match.groupValues[1], match.groupValues[2], format = EmojiReaction.FORMAT_IOS_GENERIC)
            }
        }
        strings.iosGenericRemoved?.takeIf { it.isNotBlank() }
            ?.let { pattern ->
            removalPatterns[Regex(pattern)] = { match ->
                ParsedEmojiReaction(match.groupValues[1], match.groupValues[2], isRemoval = true, format = EmojiReaction.FORMAT_IOS_GENERIC)
            }
        }

        Timber.d("Loaded emoji regex patterns for $localeTag from assets")
    }

    private fun loadEmojiPatternEntriesFromAssets(): List<Pair<String, EmojiPatternStrings>> {
        val dir = "emojis"
        val files = context.assets.list(dir) ?: emptyArray()
        return files.filter { it.endsWith(".json", ignoreCase = true) }
            .mapNotNull { filename ->
                val localeTag = filename.removeSuffix(".json")
                try {
                    val json = context.assets.open("$dir/$filename")
                        .bufferedReader().use {
                            it.readText()
                        }
                    val data = parseEmojiPatternsJson(json)
                    localeTag to data
                } catch (e: Exception) {
                    Timber.w(e, "Failed parsing emoji patterns asset: $filename")
                    null
                }
            }
    }

    private fun parseEmojiPatternsJson(json: String): EmojiPatternStrings {
        val adapter = moshi.adapter(EmojiPatternStrings::class.java)
        return requireNotNull(adapter.fromJson(json)) { "Invalid emoji patterns JSON" }
    }

    override fun parseEmojiReaction(body: String): ParsedEmojiReaction? {
        val removal = parseRemoval(body)
        if (removal != null) return removal

        for ((pattern, parser) in reactionPatterns) {
            val match = pattern.find(body) ?: continue
            val result = parser(match) ?: continue

            Timber.d("Reaction found with ${result.emoji}")
            return result
        }

        return null
    }

    private fun parseRemoval(body: String): ParsedEmojiReaction? {
        for ((pattern, parser) in removalPatterns) {
            val match = pattern.find(body) ?: continue
            val result = parser(match) ?: continue

            Timber.d("Removal found with ${result.emoji}")
            return result
        }

        return null
    }

    override fun buildReactionBody(
        emoji: String,
        targetText: String,
        isRemoval: Boolean,
        format: String,
        mediaTarget: String?,
    ): String = when {
        format.startsWith("ios") -> buildIosReactionBody(emoji, targetText, isRemoval, mediaTarget)
        else -> buildGoogleReactionBody(emoji, targetText, isRemoval)
    }

    /**
     * Reconstructs the invisible-delimiter encoding that Google Messages (and Quik's own parser)
     * understand. The visible words are cosmetic; the hair-space / zero-width delimiters carry the
     * structure, so this is locale-independent.
     */
    private fun buildGoogleReactionBody(emoji: String, targetText: String, isRemoval: Boolean): String {
        val emojiDelim = if (isRemoval) ZWNJ else ZWSP
        val verb = if (isRemoval) "Removed " else "Reacted "
        val preposition = if (isRemoval) " from " else " to "
        return HAIR + verb + emojiDelim + emoji + emojiDelim + preposition +
                HAIR + targetText + HAIR + HAIR
    }

    private fun buildIosReactionBody(
        emoji: String,
        targetText: String,
        isRemoval: Boolean,
        mediaTarget: String?,
    ): String {
        // iOS attachment tapbacks are bare phrases ("Laughed at an image"), never quoted. Quoting
        // the media placeholder makes Messages show it as an ordinary SMS instead of a tapback.
        if (mediaTarget != null) {
            val noun = iosMediaNoun(mediaTarget)
            iosTapbackPhrase(emoji, isRemoval)?.let { phrase -> return "$phrase $noun" }
            return if (isRemoval) "Removed $emoji from $noun" else "Reacted $emoji to $noun"
        }
        val strings = templatesForCurrentLocale()
        iosTapbackTemplate(emoji, isRemoval, strings)?.let { template ->
            return String.format(template, targetText)
        }
        val generic = when {
            isRemoval -> strings?.iosGenericRemovedTemplate ?: "Removed %1\$s from “%2\$s”"
            else -> strings?.iosGenericAddedTemplate ?: "Reacted %1\$s to “%2\$s”"
        }
        return String.format(generic, emoji, targetText)
    }

    /** Unquoted noun an iPhone uses after a tapback word for captionless media. */
    private fun iosMediaNoun(mediaTarget: String): String = when (mediaTarget) {
        "image" -> "an image"
        "video" -> "a movie"
        "audio" -> "an audio message"
        else -> "an attachment"
    }

    /** English tapback wording before the quoted text or media noun, e.g. "Laughed at". */
    private fun iosTapbackPhrase(emoji: String, isRemoval: Boolean): String? = when (emoji.replace("\uFE0F", "")) {
        "❤" -> if (isRemoval) "Removed a heart from" else "Loved"
        "👍" -> if (isRemoval) "Removed a like from" else "Liked"
        "👎" -> if (isRemoval) "Removed a dislike from" else "Disliked"
        "😂" -> if (isRemoval) "Removed a laugh from" else "Laughed at"
        "‼" -> if (isRemoval) "Removed an exclamation from" else "Emphasized"
        "❓" -> if (isRemoval) "Removed a question mark from" else "Questioned"
        else -> null
    }

    /** Returns the iOS-readable template for one of the six standard tapback emojis, else null. */
    private fun iosTapbackTemplate(
        emoji: String,
        isRemoval: Boolean,
        strings: EmojiPatternStrings?,
    ): String? = when (emoji) {
        "❤️" -> if (isRemoval) strings?.iosHeartRemovedTemplate ?: "Removed a heart from “%s”"
                else strings?.iosHeartAddedTemplate ?: "Loved “%s”"
        "👍" -> if (isRemoval) strings?.iosLikeRemovedTemplate ?: "Removed a like from “%s”"
                else strings?.iosLikeAddedTemplate ?: "Liked “%s”"
        "👎" -> if (isRemoval) strings?.iosDislikeRemovedTemplate ?: "Removed a dislike from “%s”"
                else strings?.iosDislikeAddedTemplate ?: "Disliked “%s”"
        "😂" -> if (isRemoval) strings?.iosLaughRemovedTemplate ?: "Removed a laugh from “%s”"
                else strings?.iosLaughAddedTemplate ?: "Laughed at “%s”"
        "‼️" -> if (isRemoval) strings?.iosExclamationRemovedTemplate ?: "Removed an exclamation from “%s”"
                else strings?.iosExclamationAddedTemplate ?: "Emphasized “%s”"
        "❓" -> if (isRemoval) strings?.iosQuestionMarkRemovedTemplate ?: "Removed a question mark from “%s”"
                else strings?.iosQuestionMarkAddedTemplate ?: "Questioned “%s”"
        else -> null
    }

    private fun templatesForCurrentLocale(): EmojiPatternStrings? {
        val locale = Locale.getDefault()
        return patternStringsByLocale[locale.toLanguageTag().replace('-', '_')]
            ?: patternStringsByLocale[locale.language]
            ?: patternStringsByLocale["en"]
    }

    override fun resolveFormat(threadId: Long, realm: Realm): String =
        when (prefs.reactionSendFormat.get()) {
            Preferences.REACTION_FORMAT_GOOGLE -> EmojiReaction.FORMAT_GOOGLE
            Preferences.REACTION_FORMAT_IOS -> EmojiReaction.FORMAT_IOS_TAPBACK
            else -> {
                // Auto: mirror the most recent reaction format we received in this thread
                val lastReceived = realm.where(EmojiReaction::class.java)
                    .equalTo("threadId", threadId)
                    .equalTo("fromMe", false)
                    .sort("id", Sort.DESCENDING)
                    .findFirst()
                if (lastReceived?.format?.startsWith("ios") == true) EmojiReaction.FORMAT_IOS_TAPBACK
                else EmojiReaction.FORMAT_GOOGLE
            }
        }

    private fun parseTruncatedMessages(originalMessageText: String): Regex {
        val reactionText = originalMessageText.trim()

        val delimiter = MESSAGE_TRUNCATION_DELIMITER
        val index = reactionText.lastIndexOf(delimiter)
        val regexPattern = if (index == -1) {
            Regex.escape(reactionText)
        } else {
            val before = reactionText.take(index)
            Regex.escape(before) + ".*"
        }
        return Regex("^$regexPattern$", RegexOption.DOT_MATCHES_ALL)
    }

    /**
     * Search for messages in the same thread with matching text content.
     * We'll search recent messages first.
     *
     * Text-only matching is not enough for media messages with no caption: their text is empty,
     * so any blank message would look like a match. For blank targets we still prefer the nearest
     * preceding message, and we prefer a message from the other side of the conversation (we
     * react to their message and they react to ours). [reactionFromMe] is the direction of the
     * reaction message, when known.
     */
    override fun findTargetMessage(
        threadId: Long,
        originalMessageText: String,
        realm: Realm,
        reactionDate: Long?,
        reactionFromMe: Boolean?,
        mediaTarget: String?,
    ): Message? {
        // Bound the search by assuming that target messages can't be newer than their reaction
        // But since order can occasionally be messed up (in MMS usually) add a tolerance of 60 seconds
        val latestDate = reactionDate?.plus(MESSAGE_DATE_TOLERANCE_MS)
        val targetText = originalMessageText.trim()
        val isTruncated = targetText.contains(MESSAGE_TRUNCATION_DELIMITER)
        val originalMessageRegex = parseTruncatedMessages(targetText)

        val startTime = System.currentTimeMillis()
        val candidates = realm.where(Message::class.java)
            .equalTo("threadId", threadId)
            .equalTo("isEmojiReaction", false)
            .apply { latestDate?.let { lessThanOrEqualTo("date", it) } }
            .sort("date", Sort.DESCENDING)
            .limit(MAX_TEXT_MATCH_CANDIDATES)
            .findAll()

        // Match on the displayed text (important for MMS: their `body` is empty even when they
        // have a caption or captionless media, and the readable text lives in the parts). For
        // media-placeholder reactions ("😂 to an image"), match the attachment type instead.
        val matches = candidates.filter { message ->
            if (mediaTarget != null) {
                message.hasReactionMedia(mediaTarget)
            } else {
                val messageText = message.getText(false).trim()
                if (isTruncated) originalMessageRegex.matches(messageText)
                else messageText == targetText
            }
        }
        Timber.d(
            "Scanned ${candidates.size} candidate emoji targets in " +
                    "${System.currentTimeMillis() - startTime}ms"
        )

        if (matches.isEmpty()) {
            Timber.w("No target message found for reaction text.")
            return null
        }

        // A reaction normally targets the other side's message. Prefer that direction so a blank
        // target (e.g. a photo with no caption) resolves to the right message when both people
        // have recently sent media.
        val preferred = reactionFromMe?.let { fromMe ->
            matches.firstOrNull { message -> message.isMe() != fromMe }
        }
        val match = preferred ?: matches.first()
        Timber.d("Found match for reaction target: message ID ${match.id}")
        return match
    }

    /** Whether [this] message carries the kind of attachment a media-placeholder reaction targets. */
    private fun Message.hasReactionMedia(kind: String): Boolean {
        val types = parts.map { it.type.lowercase(Locale.ROOT) }
        return when (kind) {
            "image" -> types.any { it.startsWith("image/") }
            "video" -> types.any { it.startsWith("video/") }
            "audio" -> types.any { it.startsWith("audio/") }
            else -> types.any {
                it.isNotBlank() && it != "application/smil" && !it.startsWith("text/")
            }
        }
    }

    /**
     * Two reactions are from the same reactor if they're both ours, or both incoming from the same
     * address. Used to enforce one reaction per person per message.
     */
    private fun sameReactor(a: EmojiReaction, b: EmojiReaction): Boolean =
        if (b.fromMe) a.fromMe else (!a.fromMe && a.senderAddress == b.senderAddress)

    private fun removeEmojiReaction(
        reactionMessage: Message,
        reaction: ParsedEmojiReaction,
        targetMessage: Message?,
        realm: Realm,
    ) {
        if (targetMessage == null) {
            Timber.w("Cannot remove emoji reaction '${reaction.emoji}': no target message found")
            return
        }

        val fromMe = reactionMessage.isMe()
        val existingReaction = targetMessage.emojiReactions.find { candidate ->
            candidate.emoji == reaction.emoji &&
                    if (fromMe) candidate.fromMe
                    else (!candidate.fromMe && candidate.senderAddress == reactionMessage.address)
        }

        if (existingReaction != null) {
            existingReaction.deleteFromRealm()
            Timber.d("Removed emoji reaction: ${reaction.emoji} to message ${targetMessage.id}")
        } else {
            Timber.w("No existing emoji reaction found to remove: ${reaction.emoji} to message ${targetMessage.id}")
        }

    }

    override fun saveEmojiReaction(
        reactionMessage: Message,
        parsedReaction: ParsedEmojiReaction,
        targetMessage: Message?,
        realm: Realm,
    ) {
        // Any message that is a reaction is hidden from the conversation and notifications,
        // even when its target can't be resolved (for example a reaction to a captionless image
        // whose wire text is empty). Otherwise the raw "Reacted ..." SMS shows up as a new text
        // message from the sender.
        reactionMessage.isEmojiReaction = true
        realm.insertOrUpdate(reactionMessage)

        if (parsedReaction.isRemoval) {
            removeEmojiReaction(reactionMessage, parsedReaction, targetMessage, realm)
            return
        }

        val reaction = EmojiReaction().apply {
            id = keyManager.newId()
            reactionMessageId = reactionMessage.id
            senderAddress = reactionMessage.address
            emoji = parsedReaction.emoji
            originalMessageText = parsedReaction.originalMessage
            threadId = reactionMessage.threadId
            fromMe = reactionMessage.isMe()
            format = parsedReaction.format
        }
        realm.insertOrUpdate(reaction)

        if (targetMessage != null) {
            // Overwrite any previous reaction from this same reactor for this target
            val priorFromSender = targetMessage.emojiReactions.filter { sameReactor(it, reaction) }
            priorFromSender.forEach { it.deleteFromRealm() }

            targetMessage.emojiReactions.add(reaction)

            Timber.i("Saved emoji reaction: ${reaction.emoji} to message ${targetMessage.id}")
        } else {
            Timber.w("No target message, cannot save emoji reaction: ${reaction.emoji}")
        }
    }

    override fun deleteAndReparseAllEmojiReactions(realm: Realm, onProgress: (SyncRepository.SyncProgress) -> Unit) {
        val startTime = System.currentTimeMillis()

        realm.delete(EmojiReaction::class.java)
        realm.where(Message::class.java)
            .equalTo("isEmojiReaction", true)
            .findAll()
            .forEach { it.isEmojiReaction = false }

        val allMessages = realm.where(Message::class.java)
            .beginGroup()
                .beginGroup()
                    .equalTo("type", "sms")
                    .isNotEmpty("body")
                .endGroup()
                .or()
                .beginGroup()
                    .equalTo("type", "mms")
                    .notEqualTo("messageType", 130.toLong())
                    .isNotEmpty("parts.text")
                .endGroup()
            .endGroup()
            // parse oldest to newest to handle reactions & removals properly
            .sort("date", Sort.ASCENDING)
            .findAll()

        val max = allMessages?.count() ?: 0
        var progress = 0

        allMessages.forEach { message ->
            val text = message.getText(false)
            val parsedReaction = parseEmojiReaction(text)
            if (parsedReaction != null) {
                val targetMessage = findTargetMessage(
                    message.threadId,
                    parsedReaction.originalMessage,
                    realm,
                    message.date,
                    reactionFromMe = message.isMe(),
                    mediaTarget = parsedReaction.mediaTarget,
                )
                saveEmojiReaction(
                    message,
                    parsedReaction,
                    targetMessage,
                    realm,
                )
            }
            progress++
            // Update the progress every 25 messages, and then at completion
            // that way we don't spam the UI
            if (progress % 25 == 0 || progress == max) {
                onProgress(
                    SyncRepository.SyncProgress.ParsingEmojis(
                        max = max,
                        progress = progress,
                        indeterminate = false
                    )
                )
            }
        }

        // Reparsing can change which messages are hidden, so make sure conversation previews
        // point at the latest visible message rather than a reaction.
        realm.where(Conversation::class.java)
            .findAll()
            .forEach { conversation ->
                conversation.lastMessage = realm.where(Message::class.java)
                    .equalTo("threadId", conversation.id)
                    .equalTo("isEmojiReaction", false)
                    .sort("date", Sort.DESCENDING)
                    .findFirst()
            }

        val endTime = System.currentTimeMillis()
        Timber.d("Deleted and reparsed all emoji reactions in ${endTime - startTime}ms")
    }

}
