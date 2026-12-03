const admin = require("firebase-admin");
const crypto = require("node:crypto");
const { onDocumentCreated } = require("firebase-functions/v2/firestore");
const { HttpsError, onCall } = require("firebase-functions/v2/https");
const { defineSecret } = require("firebase-functions/params");
const { RtcTokenBuilder, RtcRole } = require("agora-token");

admin.initializeApp();

const AGORA_APP_ID = "babf1a2037454642a16ea4570feb3f75";
const agoraAppCertificate = defineSecret("AGORA_APP_CERTIFICATE");
const AGORA_TOKEN_TTL_SECONDS = 60 * 60;

function getAgoraUid(participantIds, userId) {
  const usedUids = new Set();
  let userAgoraUid = null;

  for (const participantId of participantIds) {
    let uid = crypto.createHash("sha256").update(participantId).digest().readUInt32BE(0) & 0x7fffffff;
    if (uid === 0) uid = 1;
    while (usedUids.has(uid)) {
      uid = uid === 0x7fffffff ? 1 : uid + 1;
    }
    usedUids.add(uid);
    if (participantId === userId) userAgoraUid = uid;
  }

  return userAgoraUid;
}

exports.generateAgoraRtcToken = onCall(
  {
    region: "asia-southeast1",
    secrets: [agoraAppCertificate],
  },
  async (request) => {
    const userId = request.auth?.uid;
    if (!userId) {
      throw new HttpsError("unauthenticated", "Sign in before joining a call.");
    }

    const channelName = request.data?.channelName;
    if (
      typeof channelName !== "string" ||
      !/^[A-Za-z0-9_-]{1,64}$/.test(channelName)
    ) {
      throw new HttpsError("invalid-argument", "A valid Agora channel name is required.");
    }

    const callSnapshot = await admin
      .firestore()
      .collection("calls")
      .where("channelName", "==", channelName)
      .limit(2)
      .get();
    const callDocument = callSnapshot.docs.find((document) =>
      document.get("participantIds")?.includes(userId)
    );

    if (!callDocument) {
      throw new HttpsError("permission-denied", "You are not a participant in this call.");
    }

    const callStatus = callDocument.get("status");
    if (!["calling", "accepted"].includes(callStatus)) {
      throw new HttpsError("failed-precondition", "This call is no longer active.");
    }

    const participantIds = callDocument.get("participantIds");
    const uid = getAgoraUid(participantIds, userId);
    if (!uid) {
      throw new HttpsError("failed-precondition", "The call participants are invalid.");
    }

    const tokenExpiresAt = Math.floor(Date.now() / 1000) + AGORA_TOKEN_TTL_SECONDS;
    const token = RtcTokenBuilder.buildTokenWithUid(
      AGORA_APP_ID,
      agoraAppCertificate.value(),
      channelName,
      uid,
      RtcRole.PUBLISHER,
      tokenExpiresAt
    );

    return { token, uid, expiresAt: tokenExpiresAt };
  }
);

exports.deliverUserNotification = onDocumentCreated(
  "users/{userId}/notifications/{notificationId}",
  async (event) => {
    const notification = event.data?.data();
    if (!notification) return;

    const tokenSnapshot = await admin
      .firestore()
      .collection("users")
      .doc(event.params.userId)
      .collection("fcmTokens")
      .get();
    const tokenDocuments = tokenSnapshot.docs.filter(
      (document) => typeof document.data().token === "string"
    );

    if (tokenDocuments.length === 0) return;

    const data = {
      notificationId: event.params.notificationId,
      recipientId: event.params.userId,
      type: String(notification.type || "activity"),
      title: String(notification.actorName || "Talky"),
      body: String(notification.message || "You have a new notification"),
      storyId: String(notification.storyId || ""),
      commentId: String(notification.commentId || ""),
      conversationId: String(notification.conversationId || ""),
    };

    for (let index = 0; index < tokenDocuments.length; index += 500) {
      const page = tokenDocuments.slice(index, index + 500);
      const response = await admin.messaging().sendEachForMulticast({
        tokens: page.map((document) => document.data().token),
        data,
        android: { priority: "high" },
      });

      const invalidTokens = [];
      response.responses.forEach((result, responseIndex) => {
        const code = result.error?.code;
        if (
          code === "messaging/invalid-registration-token" ||
          code === "messaging/registration-token-not-registered"
        ) {
          invalidTokens.push(page[responseIndex].ref.delete());
        } else if (!result.success) {
          console.error("FCM delivery failed", {
            notificationId: event.params.notificationId,
            tokenId: page[responseIndex].id,
            code,
          });
        }
      });

      await Promise.all(invalidTokens);
    }
  }
);
