package com.example.chat.data.repository

import android.util.Log
import com.example.chat.data.model.AppNotification
import com.example.chat.data.model.Conversation
import com.example.chat.data.model.Message
import com.example.chat.data.model.User
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.Locale

class ChatRepository {
    private val firestore: FirebaseFirestore? = try {
        FirebaseFirestore.getInstance()
    } catch (_: Exception) {
        null
    }

    suspend fun searchUsers(query: String, currentUserId: String): List<User> {
        val db = firestore ?: return emptyList()
        return try {
            val snapshot = try {
                db.collection("users").get(com.google.firebase.firestore.Source.SERVER).await()
            } catch (_: Exception) {
                db.collection("users").get().await()
            }
            val trimmedQuery = query.trim().lowercase(Locale.getDefault())
            snapshot.documents.mapNotNull { it.toObject(User::class.java) }
                .filter { user ->
                    user.uid != currentUserId && (
                        user.displayName.lowercase(Locale.getDefault()).contains(trimmedQuery) ||
                        user.email.lowercase(Locale.getDefault()).contains(trimmedQuery)
                    )
                }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun getAllUsers(currentUserId: String): List<User> {
        val db = firestore ?: return emptyList()
        return try {
            val snapshot = try {
                db.collection("users").get(com.google.firebase.firestore.Source.SERVER).await()
            } catch (_: Exception) {
                db.collection("users").get().await()
            }
            snapshot.documents.mapNotNull { it.toObject(User::class.java) }
                .filter { it.uid != currentUserId }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun getUser(uid: String): User? {
        val db = firestore ?: return null
        return try {
            db.collection("users").document(uid).get().await().toObject(User::class.java)
        } catch (e: Exception) {
            null
        }
    }

    suspend fun getOrCreateConversation(currentUserId: String, recipientId: String, recipientName: String, recipientPhoto: String): Result<String> {
        val db = firestore ?: return Result.failure(Exception("Firestore not initialized"))
        return try {
            val recipientDoc = try {
                db.collection("users").document(recipientId).get(com.google.firebase.firestore.Source.SERVER).await()
            } catch (_: Exception) {
                db.collection("users").document(recipientId).get().await()
            }
            if (!recipientDoc.exists()) {
                return Result.failure(Exception("This user has been deleted and cannot be messaged."))
            }

            val querySnapshot = db.collection("conversations")
                .whereArrayContains("participantIds", currentUserId)
                .get()
                .await()

            var existingConvId: String? = null
            for (doc in querySnapshot.documents) {
                val participants = doc["participantIds"] as? List<*>
                val isDirect = doc.getString("type") ?: "direct"
                if (isDirect == "direct" && participants != null && participants.contains(recipientId) && participants.size == 2) {
                    existingConvId = doc.getString("conversationId") ?: doc.id
                    break
                }
            }

            if (existingConvId != null) {
                db.collection("conversations").document(existingConvId).update(
                    "deletedFor", FieldValue.arrayRemove(currentUserId)
                ).await()
                return Result.success(existingConvId)
            }

            val convRef = db.collection("conversations").document()
            val conversationId = convRef.id

            val currentUserDoc = db.collection("users").document(currentUserId).get().await()
            val currentUserName = currentUserDoc.getString("displayName") ?: "User"
            val currentUserPhoto = currentUserDoc.getString("photoUrl") ?: ""

            val conversation = Conversation(
                conversationId = conversationId,
                type = "direct",
                participantIds = listOf(currentUserId, recipientId),
                participantNames = mapOf(
                    currentUserId to currentUserName,
                    recipientId to recipientName
                ),
                participantPhotos = mapOf(
                    currentUserId to currentUserPhoto,
                    recipientId to recipientPhoto
                ),
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                lastMessage = "Started a conversation",
                lastMessageAt = System.currentTimeMillis(),
                lastMessageSenderId = currentUserId,
                isPinned = false,
                isArchived = false,
                isMuted = false
            )

            convRef.set(conversation).await()
            Result.success(conversationId)
        } catch (_: Exception) {
            Result.failure(Exception("Failed to create conversation."))
        }
    }

    suspend fun createGroupConversation(currentUserId: String, groupName: String, participantUids: List<String>, groupPhotoUrl: String = ""): Result<String> {
        val db = firestore ?: return Result.failure(Exception("Firestore not initialized"))
        return try {
            val convRef = db.collection("conversations").document()
            val conversationId = convRef.id

            val allUids = (participantUids + currentUserId).distinct()

            val namesMap = mutableMapOf<String, String>()
            val photosMap = mutableMapOf<String, String>()

            for (uid in allUids) {
                val userDoc = db.collection("users").document(uid).get().await()
                if (userDoc.exists()) {
                    val name = userDoc.getString("displayName") ?: "User"
                    val photo = userDoc.getString("photoUrl") ?: ""
                    namesMap[uid] = name
                    photosMap[uid] = photo
                }
            }

            val finalGroupName = groupName.trim().ifBlank { "Group Chat" }
            namesMap["groupName"] = finalGroupName
            if (groupPhotoUrl.isNotBlank()) {
                photosMap["groupPhoto"] = groupPhotoUrl
            }

            val conversation = Conversation(
                conversationId = conversationId,
                type = "group",
                groupName = finalGroupName,
                groupPhoto = groupPhotoUrl,
                participantIds = allUids,
                participantNames = namesMap,
                participantPhotos = photosMap,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                lastMessage = "Group created",
                lastMessageAt = System.currentTimeMillis(),
                lastMessageSenderId = currentUserId,
                isPinned = false,
                isArchived = false,
                isMuted = false
            )

            convRef.set(conversation).await()
            Result.success(conversationId)
        } catch (_: Exception) {
            Result.failure(Exception("Failed to create group conversation."))
        }
    }

    fun getConversationsFlow(userId: String): Flow<List<Conversation>> = callbackFlow {
        val db = firestore
        if (db == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val listener = db.collection("conversations")
            .whereArrayContains("participantIds", userId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    trySend(emptyList())
                    return@addSnapshotListener
                }
                val rawConversations = snapshot?.documents?.mapNotNull { doc ->
                    doc.toObject(Conversation::class.java)?.copy(conversationId = doc.id)
                } ?: emptyList()

                launch {
                    val existingUserIds = try {
                        val usersSnapshot = try {
                            db.collection("users").get(com.google.firebase.firestore.Source.SERVER).await()
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            db.collection("users").get().await()
                        }
                        usersSnapshot.documents.map { it.id }.toSet()
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        Log.e(
                            "ChatRepository",
                            "Unable to verify conversation participants; showing conversations without filtering",
                            error
                        )
                        null
                    }

                    val validConversations = mutableListOf<Conversation>()
                    for (conv in rawConversations) {
                        if (conv.deletedFor.contains(userId)) continue
                        if (conv.type == "direct") {
                            val recipientId = conv.participantIds.firstOrNull { it != userId } ?: ""
                            if (
                                recipientId.isBlank() ||
                                existingUserIds == null ||
                                existingUserIds.contains(recipientId)
                            ) {
                                validConversations.add(conv)
                            }
                        } else {
                            validConversations.add(conv)
                        }
                    }

                    val sortedConvs = validConversations.sortedWith(
                        compareByDescending<Conversation> { it.isPinnedFor(userId) }
                            .thenByDescending { maxOf(it.lastMessageAt, it.updatedAt) }
                    )
                    trySend(sortedConvs)
                }

                for (doc in snapshot?.documentChanges.orEmpty()) {
                    if (doc.type == DocumentChange.Type.MODIFIED || doc.type == DocumentChange.Type.ADDED) {
                        val conv = doc.document.toObject(Conversation::class.java).copy(conversationId = doc.document.id)
                        if (conv.lastMessageSenderId.isNotBlank() && conv.lastMessageSenderId != userId) {
                            if (conv.deletedFor.contains(userId)) {
                                launch {
                                    try {
                                        db.collection("conversations").document(conv.conversationId).update(
                                            "deletedFor", FieldValue.arrayRemove(userId)
                                        ).await()
                                    } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                }
            }
        awaitClose { listener.remove() }
    }

    fun getMessagesFlow(conversationId: String): Flow<List<Message>> = callbackFlow {
        val db = firestore
        if (db == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val listener = db.collection("conversations")
            .document(conversationId)
            .collection("messages")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
            .limitToLast(MESSAGE_PAGE_SIZE)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    trySend(emptyList())
                    return@addSnapshotListener
                }
                val messages = snapshot?.documents?.mapNotNull { doc ->
                    doc.toObject(Message::class.java)?.copy(messageId = doc.id)
                } ?: emptyList()
                trySend(messages)
            }
        awaitClose { listener.remove() }
    }

    suspend fun getOlderMessages(conversationId: String, oldestMessage: Message): List<Message> {
        val db = firestore ?: throw IllegalStateException("Firestore not initialized")
        val snapshot = db.collection("conversations")
            .document(conversationId)
            .collection("messages")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .orderBy(FieldPath.documentId(), Query.Direction.DESCENDING)
            .startAfter(oldestMessage.createdAt, oldestMessage.messageId)
            .limit(MESSAGE_PAGE_SIZE)
            .get()
            .await()

        return snapshot.documents.mapNotNull { doc ->
            doc.toObject(Message::class.java)?.copy(messageId = doc.id)
        }.asReversed()
    }

    suspend fun sendMessage(
        conversationId: String,
        senderId: String,
        text: String,
        messageType: String = "text",
        attachmentUrl: String = "",
        replyToText: String = "",
        replyToSenderName: String = ""
    ): Result<Unit> {
        val db = firestore ?: return Result.failure(Exception("Firestore not initialized"))
        return try {
            val convDoc = db.collection("conversations").document(conversationId).get().await()
            val participants = convDoc["participantIds"] as? List<*>
            val type = convDoc.getString("type") ?: "direct"
            if (type == "direct" && participants != null) {
                val recipientId = participants.firstOrNull { it != senderId } as? String
                if (recipientId != null) {
                    val recipientDoc = try {
                        db.collection("users").document(recipientId).get(com.google.firebase.firestore.Source.SERVER).await()
                    } catch (_: Exception) {
                        db.collection("users").document(recipientId).get().await()
                    }
                    if (!recipientDoc.exists()) {
                        return Result.failure(Exception("This user has been deleted and cannot be messaged."))
                    }
                }
            }

            val msgRef = db.collection("conversations")
                .document(conversationId)
                .collection("messages")
                .document()

            val messageId = msgRef.id
            val message = Message(
                messageId = messageId,
                conversationId = conversationId,
                senderId = senderId,
                text = text,
                messageType = messageType,
                attachmentUrl = attachmentUrl,
                createdAt = System.currentTimeMillis(),
                replyToText = replyToText,
                replyToSenderName = replyToSenderName
            )

            msgRef.set(message).await()

            val summary = if (messageType == "image") "📷 Photo" else if (messageType == "video") "🎥 Video" else if (messageType == "audio") "🎤 Voice message" else text

            val currentUnreads = (convDoc["unreadCounts"] as? Map<*, *>)?.mapNotNull { (k, v) ->
                val key = k as? String
                val value = (v as? Number)?.toInt()
                if (key != null && value != null) key to value else null
            }?.toMap()?.toMutableMap() ?: mutableMapOf()

            if (participants != null) {
                for (p in participants) {
                    val participantId = p as? String
                    if (participantId != null && participantId != senderId) {
                        val count = currentUnreads[participantId] ?: 0
                        currentUnreads[participantId] = count + 1
                    }
                }
            }

            db.collection("conversations")
                .document(conversationId)
                .update(
                    mapOf(
                        "deletedFor" to FieldValue.arrayRemove(senderId),
                        "lastMessage" to summary,
                        "lastMessageAt" to System.currentTimeMillis(),
                        "lastMessageSenderId" to senderId,
                        "lastMessageStatus" to "sent",
                        "unreadCounts" to currentUnreads,
                        "updatedAt" to System.currentTimeMillis()
                    )
                ).await()

            val participantNames = convDoc["participantNames"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val participantPhotos = convDoc["participantPhotos"] as? Map<*, *> ?: emptyMap<Any, Any>()
            participants.orEmpty().filterIsInstance<String>()
                .filter { it != senderId }
                .forEach { recipientId ->
                    try {
                        val notificationRef = db.collection("users")
                            .document(recipientId)
                            .collection("notifications")
                            .document()
                        notificationRef.set(
                            AppNotification(
                                notificationId = notificationRef.id,
                                type = "message",
                                actorId = senderId,
                                actorName = participantNames[senderId] as? String ?: "User",
                                actorPhoto = participantPhotos[senderId] as? String ?: "",
                                message = if (type == "group") {
                                    "sent a message in ${convDoc.getString("groupName").orEmpty().ifBlank { "a group" }}"
                                } else {
                                    "sent you a message"
                                },
                                createdAt = message.createdAt,
                                conversationId = conversationId
                            )
                        ).await()
                    } catch (error: Exception) {
                        Log.e("ChatRepository", "Failed to create in-app message notification", error)
                    }
                }

            Result.success(Unit)
        } catch (_: Exception) {
            Result.failure(Exception("Failed to send message."))
        }
    }

    suspend fun togglePin(conversationId: String, userId: String, currentPinState: Boolean) {
        val db = firestore ?: return
        try {
            val newPinState = !currentPinState
            if (newPinState) {
                db.collection("conversations").document(conversationId).update(
                    mapOf(
                        "pinnedBy" to FieldValue.arrayUnion(userId),
                        "isPinned" to true
                    )
                ).await()
            } else {
                db.collection("conversations").document(conversationId).update(
                    mapOf(
                        "pinnedBy" to FieldValue.arrayRemove(userId),
                        "isPinned" to false
                    )
                ).await()
            }
        } catch (_: Exception) {}
    }

    suspend fun toggleArchive(conversationId: String, userId: String, currentArchiveState: Boolean) {
        val db = firestore ?: return
        try {
            val newArchiveState = !currentArchiveState
            if (newArchiveState) {
                db.collection("conversations").document(conversationId).update(
                    mapOf(
                        "archivedBy" to FieldValue.arrayUnion(userId),
                        "isArchived" to true
                    )
                ).await()
            } else {
                db.collection("conversations").document(conversationId).update(
                    mapOf(
                        "archivedBy" to FieldValue.arrayRemove(userId),
                        "isArchived" to false
                    )
                ).await()
            }
        } catch (_: Exception) {}
    }

    suspend fun toggleMute(conversationId: String, userId: String, currentMuteState: Boolean) {
        val db = firestore ?: return
        try {
            val newMuteState = !currentMuteState
            if (newMuteState) {
                db.collection("conversations").document(conversationId).update(
                    mapOf(
                        "mutedBy" to FieldValue.arrayUnion(userId),
                        "isMuted" to true
                    )
                ).await()
            } else {
                db.collection("conversations").document(conversationId).update(
                    mapOf(
                        "mutedBy" to FieldValue.arrayRemove(userId),
                        "isMuted" to false
                    )
                ).await()
            }
        } catch (_: Exception) {}
    }

    suspend fun deleteConversationForUser(conversationId: String, userId: String) {
        val db = firestore ?: return
        try {
            db.collection("conversations").document(conversationId).update(
                mapOf(
                    "deletedFor" to FieldValue.arrayUnion(userId)
                )
            ).await()
        } catch (_: Exception) {}
    }



    suspend fun deleteMessage(conversationId: String, messageId: String) {
        val db = firestore ?: return
        try {
            db.collection("conversations")
                .document(conversationId)
                .collection("messages")
                .document(messageId)
                .delete()
                .await()
        } catch (_: Exception) {}
    }

    companion object {
        const val MESSAGE_PAGE_SIZE = 20L
    }
}
