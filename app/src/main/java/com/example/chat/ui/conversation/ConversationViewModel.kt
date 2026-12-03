package com.example.chat.ui.conversation

import android.content.Context
import android.media.MediaRecorder
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.chat.core.utils.CloudinaryUploader
import com.example.chat.data.model.Conversation
import com.example.chat.data.model.Message
import com.example.chat.data.model.User
import com.example.chat.data.repository.AuthRepository
import com.example.chat.data.repository.ChatRepository
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File

data class ConversationUiState(
    val messages: List<Message> = emptyList(),
    val conversation: Conversation? = null,
    val recipientPhoto: String = "",
    val recipientIsOnline: Boolean = false,
    val recipientLastSeenAt: Any? = null,
    val isLoading: Boolean = true,
    val messageInput: String = "",
    val isUploading: Boolean = false,
    val uploadProgress: Int = 0,
    val replyingToMessage: Message? = null,
    val isRecordingVoice: Boolean = false,
    val isLoadingOlderMessages: Boolean = false,
    val hasMoreMessages: Boolean = true
)

class ConversationViewModel(
    val conversationId: String
) : ViewModel() {
    private val authRepository = AuthRepository()
    private val chatRepository = ChatRepository()
    private val firestore = FirebaseFirestore.getInstance()

    val currentUserId: String = authRepository.currentUserId ?: ""

    private val _uiState = MutableStateFlow(ConversationUiState())
    val uiState: StateFlow<ConversationUiState> = _uiState.asStateFlow()

    private var conversationListener: ListenerRegistration? = null
    private var recipientListener: ListenerRegistration? = null
    private var currentObservedRecipientId: String? = null
    private var olderMessages: List<Message> = emptyList()
    private var isLoadingOlderMessages = false
    private var hasMoreMessages = true

    init {
        loadData()
    }

    override fun onCleared() {
        super.onCleared()
        conversationListener?.remove()
        recipientListener?.remove()
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {}
        try {
            mediaRecorder?.release()
        } catch (_: Exception) {}
        mediaRecorder = null
    }

    private fun loadData() {
        conversationListener?.remove()
        conversationListener = firestore.collection("conversations").document(conversationId)
            .addSnapshotListener { doc, _ ->
                val conversation = doc?.toObject(Conversation::class.java)
                if (conversation != null) {
                    val recipientId = conversation.participantIds.firstOrNull { it != currentUserId } ?: ""
                    val recipientPhoto = conversation.participantPhotos[recipientId] ?: ""

                    _uiState.update {
                        it.copy(
                            conversation = conversation,
                            recipientPhoto = recipientPhoto
                        )
                    }

                    if (recipientId.isNotBlank() && recipientId != currentObservedRecipientId) {
                        currentObservedRecipientId = recipientId
                        recipientListener?.remove()
                        recipientListener = firestore.collection("users").document(recipientId).addSnapshotListener { userDoc, _ ->
                            val user = userDoc?.toObject(User::class.java)
                            if (user != null) {
                                _uiState.update {
                                    it.copy(
                                        recipientPhoto = user.photoUrl.ifBlank { recipientPhoto },
                                        recipientIsOnline = user.isOnline,
                                        recipientLastSeenAt = user.lastSeenAt
                                    )
                                }
                            }
                        }
                    }
                }
            }

        viewModelScope.launch {
            chatRepository.getMessagesFlow(conversationId).collect { messages ->
                val combinedMessages = (olderMessages + messages)
                    .distinctBy { it.messageId }
                    .sortedWith(compareBy<Message> { it.createdAt }.thenBy { it.messageId })
                _uiState.update {
                    it.copy(
                        messages = combinedMessages,
                        isLoading = false,
                        hasMoreMessages = hasMoreMessages
                    )
                }
                markMessagesAsSeen(combinedMessages)
            }
        }
    }

    fun loadOlderMessages() {
        val oldestMessage = _uiState.value.messages.firstOrNull() ?: return
        if (isLoadingOlderMessages || !hasMoreMessages) return

        isLoadingOlderMessages = true
        _uiState.update { it.copy(isLoadingOlderMessages = true) }
        viewModelScope.launch {
            try {
                val page = chatRepository.getOlderMessages(conversationId, oldestMessage)
                if (page.isEmpty()) {
                    hasMoreMessages = false
                } else {
                    olderMessages = (olderMessages + page)
                        .distinctBy { it.messageId }
                        .sortedWith(compareBy<Message> { it.createdAt }.thenBy { it.messageId })
                    if (page.size.toLong() < ChatRepository.MESSAGE_PAGE_SIZE) {
                        hasMoreMessages = false
                    }
                }
                _uiState.update { state ->
                    state.copy(
                        messages = (olderMessages + state.messages)
                            .distinctBy { it.messageId }
                            .sortedWith(compareBy<Message> { it.createdAt }.thenBy { it.messageId }),
                        hasMoreMessages = hasMoreMessages
                    )
                }
            } catch (error: Exception) {
                Log.e("ConversationViewModel", "Failed to load older messages", error)
            } finally {
                isLoadingOlderMessages = false
                _uiState.update { it.copy(isLoadingOlderMessages = false) }
            }
        }
    }

    private fun markMessagesAsSeen(messages: List<Message>) {
        if (currentUserId.isBlank()) return

        viewModelScope.launch {
            try {
                val unread = messages.filter {
                    it.senderId != currentUserId && (it.status != "seen" || !it.readBy.contains(currentUserId))
                }

                if (unread.isNotEmpty()) {
                    val batch = firestore.batch()
                    for (msg in unread) {
                        val ref = firestore.collection("conversations")
                            .document(conversationId)
                            .collection("messages")
                            .document(msg.messageId)
                        batch.update(ref, mapOf("status" to "seen", "readBy" to com.google.firebase.firestore.FieldValue.arrayUnion(currentUserId)))
                    }
                    batch.commit().await()
                }

                val convDoc = firestore.collection("conversations").document(conversationId).get().await()
                val currentUnreads = (convDoc["unreadCounts"] as? Map<*, *>)?.mapNotNull { (k, v) ->
                    val key = k as? String
                    val value = (v as? Number)?.toInt()
                    if (key != null && value != null) key to value else null
                }?.toMap()?.toMutableMap() ?: mutableMapOf()

                if ((currentUnreads[currentUserId] ?: 0) > 0 || unread.isNotEmpty()) {
                    currentUnreads[currentUserId] = 0
                    firestore.collection("conversations").document(conversationId).update(
                        mapOf(
                            "lastMessageStatus" to "seen",
                            "unreadCounts" to currentUnreads
                        )
                    ).await()
                }
            } catch (_: Exception) {}
        }
    }

    fun updateMessageInput(input: String) {
        _uiState.update { it.copy(messageInput = input) }
    }

    fun updateNickname(targetUserId: String, nickname: String) {
        viewModelScope.launch {
            try {
                val trimmed = nickname.trim()
                firestore.collection("conversations")
                    .document(conversationId)
                    .update("nicknames.$targetUserId", trimmed)
                    .await()
            } catch (_: Exception) {}
        }
    }

    fun updateThemeColor(theme: String) {
        viewModelScope.launch {
            try {
                firestore.collection("conversations")
                    .document(conversationId)
                    .update("themeColor", theme)
                    .await()
            } catch (_: Exception) {}
        }
    }

    fun setReplyingToMessage(message: Message?) {
        _uiState.update { it.copy(replyingToMessage = message) }
    }

    fun reactToMessage(messageId: String, emoji: String) {
        if (messageId.isBlank() || currentUserId.isBlank()) return

        viewModelScope.launch {
            try {
                val messageRef = firestore.collection("conversations")
                    .document(conversationId)
                    .collection("messages")
                    .document(messageId)
                firestore.runTransaction { transaction ->
                    val snapshot = transaction.get(messageRef)
                    val reactions = (snapshot.get("reactions") as? Map<*, *>)
                        ?.mapNotNull { (userId, reaction) ->
                            val uid = userId as? String
                            val value = reaction as? String
                            if (uid != null && value != null) uid to value else null
                        }
                        ?.toMap()
                        ?.toMutableMap()
                        ?: mutableMapOf()

                    if (reactions[currentUserId] == emoji) {
                        reactions.remove(currentUserId)
                    } else {
                        reactions[currentUserId] = emoji
                    }
                    transaction.update(messageRef, "reactions", reactions)
                }.await()
            } catch (error: Exception) {
                android.util.Log.e("ConversationViewModel", "Failed to react to message", error)
            }
        }
    }

    fun sendMessage() {
        val text = uiState.value.messageInput.trim()
        if (text.isBlank() || currentUserId.isBlank()) return

        val replyMsg = uiState.value.replyingToMessage
        val replyText = replyMsg?.text ?: ""
        val replySenderName = if (replyMsg != null) {
            val conv = uiState.value.conversation
            val name = conv?.participantNames?.get(replyMsg.senderId) ?: "User"
            val nick = conv?.nicknames?.get(replyMsg.senderId) ?: ""
            if (nick.isNotBlank()) nick else name
        } else ""

        viewModelScope.launch {
            _uiState.update { it.copy(messageInput = "", replyingToMessage = null) }
            chatRepository.sendMessage(conversationId, currentUserId, text, replyToText = replyText, replyToSenderName = replySenderName)
        }
    }

    fun sendMessageText(text: String) {
        if (text.isBlank() || currentUserId.isBlank()) return
        viewModelScope.launch {
            chatRepository.sendMessage(conversationId, currentUserId, text)
        }
    }

    fun deleteMessage(messageId: String) {
        viewModelScope.launch {
            chatRepository.deleteMessage(conversationId, messageId)
        }
    }

    fun fetchAvailableUsers(onResult: (List<User>) -> Unit) {
        viewModelScope.launch {
            val users = chatRepository.getAllUsers(currentUserId)
            onResult(users)
        }
    }

    fun createGroup(groupName: String, selectedUserIds: List<String>, groupPhotoUrl: String = "", onCreated: (groupConvId: String, groupName: String) -> Unit) {
        val conv = uiState.value.conversation
        val currentParticipants = conv?.participantIds ?: listOf(currentUserId)
        val allParticipants = (currentParticipants + selectedUserIds).distinct()
        viewModelScope.launch {
            val result = chatRepository.createGroupConversation(currentUserId, groupName, allParticipants, groupPhotoUrl)
            result.getOrNull()?.let { newConvId ->
                onCreated(newConvId, groupName)
            }
        }
    }

    fun updateNicknames(recipientId: String, myNickname: String, recipientNickname: String, myName: String, recipientOriginalName: String) {
        viewModelScope.launch {
            try {
                val myTrimmed = myNickname.trim()
                val recipientTrimmed = recipientNickname.trim()

                val updates = mutableMapOf<String, Any>()
                if (myTrimmed.isNotBlank()) {
                    updates["nicknames.$currentUserId"] = myTrimmed
                }
                if (recipientTrimmed.isNotBlank() && recipientId.isNotBlank()) {
                    updates["nicknames.$recipientId"] = recipientTrimmed
                }

                if (updates.isNotEmpty()) {
                    firestore.collection("conversations")
                        .document(conversationId)
                        .update(updates)
                        .await()

                    val systemText = buildString {
                        if (myTrimmed.isNotBlank() && recipientTrimmed.isBlank()) {
                            append("$myName changed their nickname to $myTrimmed.")
                        } else if (recipientTrimmed.isNotBlank() && myTrimmed.isBlank()) {
                            append("$myName changed $recipientOriginalName's nickname to $recipientTrimmed.")
                        } else if (myTrimmed.isNotBlank() && recipientTrimmed.isNotBlank()) {
                            append("$myName changed their nickname to $myTrimmed and $recipientOriginalName's nickname to $recipientTrimmed.")
                        }
                    }.trim()

                    if (systemText.isNotBlank()) {
                        chatRepository.sendMessage(
                            conversationId = conversationId,
                            senderId = currentUserId,
                            text = systemText,
                            messageType = "system"
                        )
                    }
                }
            } catch (_: Exception) {}
        }
    }

    fun addMemberToGroup(userIdToAdd: String, userName: String, userPhoto: String, adminName: String, onAdded: () -> Unit) {
        viewModelScope.launch {
            try {
                firestore.collection("conversations").document(conversationId).update(
                    mapOf(
                        "participantIds" to com.google.firebase.firestore.FieldValue.arrayUnion(userIdToAdd),
                        "participantNames.$userIdToAdd" to userName,
                        "participantPhotos.$userIdToAdd" to userPhoto
                    )
                ).await()

                chatRepository.sendMessage(
                    conversationId = conversationId,
                    senderId = currentUserId,
                    text = "$adminName added $userName to the group.",
                    messageType = "system"
                )
                onAdded()
            } catch (_: Exception) {}
        }
    }

    fun updateGroupMemberNickname(targetUserId: String, targetName: String, nickname: String, adminName: String) {
        viewModelScope.launch {
            try {
                val trimmed = nickname.trim()
                firestore.collection("conversations")
                    .document(conversationId)
                    .update("nicknames.$targetUserId", trimmed)
                    .await()

                val sysText = if (trimmed.isBlank()) {
                    "$adminName removed nickname for $targetName."
                } else {
                    "$adminName changed $targetName's nickname to $trimmed."
                }
                chatRepository.sendMessage(
                    conversationId = conversationId,
                    senderId = currentUserId,
                    text = sysText,
                    messageType = "system"
                )
            } catch (_: Exception) {}
        }
    }

    fun updateGroupPhoto(newPhotoUrl: String, adminName: String) {
        viewModelScope.launch {
            try {
                firestore.collection("conversations")
                    .document(conversationId)
                    .update(
                        mapOf(
                            "groupPhoto" to newPhotoUrl,
                            "participantPhotos.groupPhoto" to newPhotoUrl
                        )
                    )
                    .await()

                chatRepository.sendMessage(
                    conversationId = conversationId,
                    senderId = currentUserId,
                    text = "$adminName changed the group picture.",
                    messageType = "system"
                )
            } catch (_: Exception) {}
        }
    }

    fun updateGroupName(newGroupName: String, adminName: String) {
        viewModelScope.launch {
            try {
                val trimmed = newGroupName.trim()
                if (trimmed.isBlank()) return@launch
                firestore.collection("conversations")
                    .document(conversationId)
                    .update(
                        mapOf(
                            "groupName" to trimmed,
                            "participantNames.groupName" to trimmed
                        )
                    )
                    .await()

                chatRepository.sendMessage(
                    conversationId = conversationId,
                    senderId = currentUserId,
                    text = "$adminName changed the group name to $trimmed.",
                    messageType = "system"
                )
            } catch (_: Exception) {}
        }
    }

    fun sendMediaMessage(context: Context, uri: Uri, type: String = "") {
        sendMultipleMediaMessages(context, listOf(uri))
    }

    fun sendMultipleMediaMessages(context: Context, uris: List<Uri>) {
        if (currentUserId.isBlank() || uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUploading = true, uploadProgress = 0) }
            try {
                val total = uris.size
                val imageUris = mutableListOf<Uri>()
                val videoUris = mutableListOf<Uri>()
                val audioUris = mutableListOf<Uri>()

                uris.forEach { uri ->
                    val mimeType = context.contentResolver.getType(uri) ?: ""
                    val path = uri.toString().lowercase()
                    val isAudio = mimeType.startsWith("audio", ignoreCase = true) || path.endsWith(".3gp") || path.endsWith(".m4a") || path.endsWith(".mp3") || path.endsWith(".wav") || path.endsWith(".aac")
                    val isVideo = mimeType.startsWith("video", ignoreCase = true) || path.endsWith(".mp4") || path.endsWith(".mov") || path.endsWith(".mkv") || path.endsWith(".webm")

                    if (isAudio) {
                        audioUris.add(uri)
                    } else if (isVideo) {
                        videoUris.add(uri)
                    } else {
                        imageUris.add(uri)
                    }
                }

                // 1. Send audio files individually
                for (audioUri in audioUris) {
                    uploadAndSendSingleItem(context, audioUri, "audio")
                }

                // 2. Send video files individually
                for (videoUri in videoUris) {
                    uploadAndSendSingleItem(context, videoUri, "video")
                }

                // 3. Send image files (single as "image", multiple as "media_group")
                if (imageUris.isNotEmpty()) {
                    if (imageUris.size == 1) {
                        uploadAndSendSingleItem(context, imageUris.first(), "image")
                    } else {
                        val downloadUrls = mutableListOf<String>()
                        imageUris.forEachIndexed { index, uri ->
                            val progressPercent = ((index + 1) * 100) / total
                            _uiState.update { it.copy(uploadProgress = progressPercent) }

                            val downloadUrl = CloudinaryUploader.uploadToCloudinary(
                                context = context,
                                imageUri = uri,
                                cloudName = "tmtqcamm",
                                uploadPreset = "chatly_unsigned"
                            )
                            if (downloadUrl != null) {
                                downloadUrls.add(downloadUrl)
                            }
                        }

                        if (downloadUrls.isNotEmpty()) {
                            val textSummary = "📷 Media Album (${downloadUrls.size})"
                            val msgRef = firestore.collection("conversations")
                                .document(conversationId)
                                .collection("messages")
                                .document()

                            val messageId = msgRef.id
                            val message = Message(
                                messageId = messageId,
                                conversationId = conversationId,
                                senderId = currentUserId,
                                text = textSummary,
                                messageType = "media_group",
                                attachmentUrl = downloadUrls.firstOrNull() ?: "",
                                attachmentUrls = downloadUrls,
                                createdAt = System.currentTimeMillis()
                            )

                            msgRef.set(message).await()

                            firestore.collection("conversations")
                                .document(conversationId)
                                .update(
                                    mapOf(
                                        "lastMessage" to textSummary,
                                        "lastMessageAt" to System.currentTimeMillis(),
                                        "lastMessageSenderId" to currentUserId,
                                        "updatedAt" to System.currentTimeMillis()
                                    )
                                ).await()
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                _uiState.update { it.copy(isUploading = false, uploadProgress = 0) }
            }
        }
    }

    private suspend fun uploadAndSendSingleItem(context: Context, uri: Uri, type: String) {
        try {
            val downloadUrl = CloudinaryUploader.uploadToCloudinary(
                context = context,
                imageUri = uri,
                cloudName = "tmtqcamm",
                uploadPreset = "chatly_unsigned"
            )

            if (downloadUrl != null) {
                val textSummary = when (type) {
                    "image" -> "📷 Photo"
                    "video" -> "📹 Video"
                    "audio" -> "🎤 Voice message"
                    else -> "📎 Attachment"
                }

                val msgRef = firestore.collection("conversations")
                    .document(conversationId)
                    .collection("messages")
                    .document()

                val messageId = msgRef.id
                val message = Message(
                    messageId = messageId,
                    conversationId = conversationId,
                    senderId = currentUserId,
                    text = textSummary,
                    messageType = type,
                    attachmentUrl = downloadUrl,
                    createdAt = System.currentTimeMillis()
                )

                msgRef.set(message).await()

                firestore.collection("conversations")
                    .document(conversationId)
                    .update(
                        mapOf(
                            "lastMessage" to textSummary,
                            "lastMessageAt" to System.currentTimeMillis(),
                            "lastMessageSenderId" to currentUserId,
                            "updatedAt" to System.currentTimeMillis()
                        )
                    ).await()
            }
        } catch (_: Exception) {}
    }

    private var mediaRecorder: MediaRecorder? = null
    var audioFile: File? = null
        private set

    fun startRecordingVoice(context: Context) {
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(isRecordingVoice = true) }
                val supportsOpus = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                audioFile = File.createTempFile(
                    "voice_",
                    if (supportsOpus) ".ogg" else ".3gp",
                    context.cacheDir
                )
                mediaRecorder = (if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    MediaRecorder(context)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }).apply {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                    if (supportsOpus) {
                        setOutputFormat(MediaRecorder.OutputFormat.OGG)
                        setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
                        setAudioEncodingBitRate(32_000)
                    } else {
                        setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                        setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                        setAudioEncodingBitRate(12_200)
                    }
                    setAudioChannels(1)
                    setOutputFile(audioFile!!.absolutePath)
                    prepare()
                    start()
                }
            } catch (_: Exception) {
                _uiState.update { it.copy(isRecordingVoice = false) }
            }
        }
    }

    fun stopAndSendVoiceMessage(context: Context) {
        viewModelScope.launch {
            try {
                mediaRecorder?.stop()
                mediaRecorder?.release()
                mediaRecorder = null
                _uiState.update { it.copy(isRecordingVoice = false) }
                audioFile?.let { file ->
                    if (file.exists() && file.length() > 0) {
                        viewModelScope.launch {
                            _uiState.update { it.copy(isUploading = true, uploadProgress = 0) }
                            uploadAndSendSingleItem(context, Uri.fromFile(file), "audio")
                            _uiState.update { it.copy(isUploading = false, uploadProgress = 0) }
                        }
                    }
                }
            } catch (_: Exception) {
                mediaRecorder = null
                _uiState.update { it.copy(isRecordingVoice = false) }
            }
        }
    }
}
