const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const OWNER_UID = "owner_alice";
const VIEWER_UID = "viewer_bob";
const ATTACKER_UID = "attacker_eve";
const DEVICE_ID = "cam_office_front_01";
const PAIRING_CODE = "K9M4X2";
const SESSION_ID = "ses_bob_001";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validPastDate(offsetMs = 5000) {
  return new Date(Date.now() - offsetMs);
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

async function seedDeviceWithViewer(includeViewer = false) {
  const created = validPastDate(15000);
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("devices").doc(DEVICE_ID).set({
      ownerId: OWNER_UID,
      deviceName: "Front Desk Cam",
      platform: "android",
      cameraFacing: "BACK",
      status: "READY",
      pairingCode: PAIRING_CODE,
      authorizedViewerUids: includeViewer ? [OWNER_UID, VIEWER_UID] : [OWNER_UID],
      pendingCommand: "NONE",
      commandSeq: 0,
      fcmTokenReady: false,
      appVersion: "1.0",
      lastHeartbeat: created,
      createdAt: created,
      updatedAt: created,
    });
    await db.collection("pairing_codes").doc(PAIRING_CODE).set({
      deviceId: DEVICE_ID,
      ownerId: OWNER_UID,
      deviceName: "Front Desk Cam",
      active: true,
      createdAt: created,
      updatedAt: created,
    });
  });
}

test("Unauthenticated users are denied all access", async () => {
  await seedDeviceWithViewer(true);
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("devices").doc(DEVICE_ID).get());
  await assertFails(unauthDb.collection("pairing_codes").doc(PAIRING_CODE).get());
  await assertFails(
    unauthDb.collection("devices").where("authorizedViewerUids", "array-contains", OWNER_UID).get()
  );
  await assertFails(unauthDb.collection("users").doc(OWNER_UID).get());
});

test("User profiles enforce owner-only isolation and block listing", async () => {
  const ownerDb = testEnv.authenticatedContext(OWNER_UID).firestore();
  const attackerDb = testEnv.authenticatedContext(ATTACKER_UID).firestore();
  const ts = validPastDate();

  await assertSucceeds(
    ownerDb.collection("users").doc(OWNER_UID).set({
      userId: OWNER_UID,
      displayName: "Alice Operator",
      preferredMode: "CAMERA",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertSucceeds(ownerDb.collection("users").doc(OWNER_UID).get());
  await assertFails(attackerDb.collection("users").doc(OWNER_UID).get());
  await assertFails(ownerDb.collection("users").get());
  await assertFails(
    ownerDb.collection("users").doc(OWNER_UID).update({
      preferredMode: "VIEWER",
      updatedAt: new Date(Date.now() + 60000), // future timestamp denied
    })
  );
});

test("Camera device creation, filtered list query, and ghost-field rejection", async () => {
  const ownerDb = testEnv.authenticatedContext(OWNER_UID).firestore();
  const attackerDb = testEnv.authenticatedContext(ATTACKER_UID).firestore();
  const ts = validPastDate();

  // Valid create matching OfficeCamRepository.ensureLocalCameraDevice (NO 'id' field)
  await assertSucceeds(
    ownerDb.collection("devices").doc(DEVICE_ID).set({
      ownerId: OWNER_UID,
      deviceName: "Reception Cam",
      platform: "android",
      cameraFacing: "BACK",
      status: "READY",
      pairingCode: PAIRING_CODE,
      authorizedViewerUids: [OWNER_UID],
      pendingCommand: "NONE",
      commandSeq: 0,
      fcmTokenReady: false,
      appVersion: "1.0",
      lastHeartbeat: ts,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Reject ghost field
  await assertFails(
    ownerDb.collection("devices").doc("cam_ghost").set({
      ownerId: OWNER_UID,
      deviceName: "Ghost Cam",
      platform: "android",
      cameraFacing: "BACK",
      status: "READY",
      pairingCode: "A2B3C4",
      authorizedViewerUids: [OWNER_UID],
      pendingCommand: "NONE",
      commandSeq: 0,
      isAdmin: true,
      lastHeartbeat: ts,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Reject unfiltered list query and cross-user reads
  await assertFails(ownerDb.collection("devices").get());
  await assertSucceeds(
    ownerDb.collection("devices").where("authorizedViewerUids", "array-contains", OWNER_UID).get()
  );
  await assertFails(attackerDb.collection("devices").doc(DEVICE_ID).get());
});

test("Pairing code allows exact GET but forbids LIST; viewer can submit pairing request", async () => {
  await seedDeviceWithViewer(false);
  const viewerDb = testEnv.authenticatedContext(VIEWER_UID).firestore();
  const attackerDb = testEnv.authenticatedContext(ATTACKER_UID).firestore();
  const ownerDb = testEnv.authenticatedContext(OWNER_UID).firestore();
  const ts = validPastDate();

  // Exact GET succeeds for signed-in viewer; LIST is forbidden to block brute-force
  await assertSucceeds(viewerDb.collection("pairing_codes").doc(PAIRING_CODE).get());
  await assertFails(viewerDb.collection("pairing_codes").get());

  // Valid pairing request with matching active pairingCode
  await assertSucceeds(
    viewerDb.collection("devices").doc(DEVICE_ID).collection("pairing_requests").doc(VIEWER_UID).set({
      deviceId: DEVICE_ID,
      ownerId: OWNER_UID,
      viewerUid: VIEWER_UID,
      viewerName: "Bob Viewer",
      pairingCode: PAIRING_CODE,
      status: "PENDING",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Invalid code rejected
  await assertFails(
    attackerDb.collection("devices").doc(DEVICE_ID).collection("pairing_requests").doc(ATTACKER_UID).set({
      deviceId: DEVICE_ID,
      ownerId: OWNER_UID,
      viewerUid: ATTACKER_UID,
      viewerName: "Eve",
      pairingCode: "ZZZZZZ",
      status: "PENDING",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Owner can approve PENDING request; viewer cannot self-approve
  await assertFails(
    viewerDb.collection("devices").doc(DEVICE_ID).collection("pairing_requests").doc(VIEWER_UID).update({
      status: "APPROVED",
      updatedAt: validPastDate(500),
    })
  );
  await assertSucceeds(
    ownerDb.collection("devices").doc(DEVICE_ID).collection("pairing_requests").doc(VIEWER_UID).update({
      status: "APPROVED",
      updatedAt: validPastDate(500),
    })
  );
});

test("Tiered viewer command permissions vs unauthorized viewer denial", async () => {
  await seedDeviceWithViewer(true);
  const viewerDb = testEnv.authenticatedContext(VIEWER_UID).firestore();
  const attackerDb = testEnv.authenticatedContext(ATTACKER_UID).firestore();

  // Authorized paired viewer can ONLY update pendingCommand, commandSeq (+1), updatedAt
  await assertSucceeds(
    viewerDb.collection("devices").doc(DEVICE_ID).update({
      pendingCommand: "SWITCH_CAMERA",
      commandSeq: 1,
      updatedAt: validPastDate(500),
    })
  );

  // Viewer CANNOT hijack pairingCode, deviceName, or authorizedViewerUids
  await assertFails(
    viewerDb.collection("devices").doc(DEVICE_ID).update({
      deviceName: "Hijacked",
      updatedAt: validPastDate(500),
    })
  );

  // Attacker cannot send commands or read device
  await assertFails(
    attackerDb.collection("devices").doc(DEVICE_ID).update({
      pendingCommand: "STOP",
      commandSeq: 2,
      updatedAt: validPastDate(500),
    })
  );
});

test("WebRTC signaling sessions & ICE candidates enforce paired access and terminal locking", async () => {
  await seedDeviceWithViewer(true);
  const ownerDb = testEnv.authenticatedContext(OWNER_UID).firestore();
  const viewerDb = testEnv.authenticatedContext(VIEWER_UID).firestore();
  const attackerDb = testEnv.authenticatedContext(ATTACKER_UID).firestore();
  const ts = validPastDate(2000);

  // Unauthorized attacker cannot open a signaling session
  await assertFails(
    attackerDb.collection("devices").doc(DEVICE_ID).collection("sessions").doc("ses_eve").set({
      deviceId: DEVICE_ID,
      ownerId: OWNER_UID,
      viewerUid: ATTACKER_UID,
      status: "OFFERED",
      cameraFacing: "BACK",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Paired viewer creates join session
  await assertSucceeds(
    viewerDb.collection("devices").doc(DEVICE_ID).collection("sessions").doc(SESSION_ID).set({
      deviceId: DEVICE_ID,
      ownerId: OWNER_UID,
      viewerUid: VIEWER_UID,
      status: "OFFERED",
      cameraFacing: "BACK",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Camera owner posts SDP offer
  await assertSucceeds(
    ownerDb.collection("devices").doc(DEVICE_ID).collection("sessions").doc(SESSION_ID).update({
      offerSdp: "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n",
      offerType: "offer",
      status: "OFFERED",
      updatedAt: validPastDate(1000),
    })
  );

  // Viewer posts SDP answer
  await assertSucceeds(
    viewerDb.collection("devices").doc(DEVICE_ID).collection("sessions").doc(SESSION_ID).update({
      answerSdp: "v=0\r\no=- 3 4 IN IP4 127.0.0.1\r\n",
      answerType: "answer",
      status: "ANSWERED",
      updatedAt: validPastDate(500),
    })
  );

  // Viewer submits ICE candidate
  await assertSucceeds(
    viewerDb.collection("devices").doc(DEVICE_ID).collection("sessions").doc(SESSION_ID)
      .collection("candidates").doc("cand_1").set({
        ownerId: OWNER_UID,
        viewerUid: VIEWER_UID,
        senderUid: VIEWER_UID,
        role: "VIEWER",
        sdpMid: "0",
        sdpMLineIndex: 0,
        candidate: "candidate:1 1 UDP 2122252543 192.168.1.5 54321 typ host",
        createdAt: validPastDate(500),
      })
  );

  // Owner closes session -> subsequent updates blocked (terminal state lock)
  await assertSucceeds(
    ownerDb.collection("devices").doc(DEVICE_ID).collection("sessions").doc(SESSION_ID).update({
      status: "CLOSED",
      updatedAt: validPastDate(200),
    })
  );
  await assertFails(
    viewerDb.collection("devices").doc(DEVICE_ID).collection("sessions").doc(SESSION_ID).update({
      status: "CONNECTED",
      updatedAt: validPastDate(100),
    })
  );
});
