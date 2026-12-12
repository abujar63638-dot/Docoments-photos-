const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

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

function validProfilePayload(uid, now = new Date(Date.now() - 1000)) {
  return {
    userId: uid,
    displayName: "Aarav Sharma",
    mobileNumber: "+919876543210",
    language: "HINGLISH",
    kdfSaltBase64: "c2FsdDEyMzQ1Njc4OTAxMjM0NTY=",
    wrappedDekByMaster: "d3JhcHBlZERla01hc3RlcjEyMzQ1Njc4OTAxMjM0NTY=",
    wrappedDekByRecovery: "d3JhcHBlZERla1JlY292ZXJ5MTIzNDU2Nzg5MDEyMzQ=",
    pinSaltBase64: "cGluc2FsdDEyMzQ1Njc4OTAxMjM0",
    wrappedDekByPin: "d3JhcHBlZERla1BpbjEyMzQ1Njc4OTAxMjM0NTY=",
    dpdpConsentAccepted: true,
    biometricEnabled: true,
    planTier: "FREE",
    createdAt: now,
    updatedAt: now,
  };
}

function validPasswordPayload(uid, now = new Date(Date.now() - 1000)) {
  return {
    userId: uid,
    category: "INSTAGRAM",
    encryptedPayload: "ZW5jcnlwdGVkUGF5bG9hZDEyMzQ1Njc4OTAxMjM0",
    ivBase64: "MTIzNDU2Nzg5MDEy",
    createdAt: now,
    updatedAt: now,
  };
}

function validDocumentPayload(uid, now = new Date(Date.now() - 1000)) {
  return {
    userId: uid,
    category: "AADHAAR",
    encryptedMetadata: "ZW5jcnlwdGVkTWV0YWRhdGExMjM0NTY3ODkw",
    metadataIvBase64: "MTIzNDU2Nzg5MDEy",
    encryptedImageBase64: "ZW5jcnlwdGVkSW1hZ2VCeXRlczEyMzQ1Njc4OTA=",
    imageIvBase64: "OTg3NjU0MzIxMDEy",
    expiryEpochMillis: 1900000000000,
    createdAt: now,
    updatedAt: now,
  };
}

test("Unauthenticated user: cannot read or write any user profile, password, or document", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).set(validProfilePayload(ALICE_UID))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("password_entries").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("password_entries")
      .doc("pw_1")
      .set(validPasswordPayload(ALICE_UID))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("document_entries").get()
  );
});

test("UserProfile: owner can create, read, update allowed fields, and delete (DPDP erasure)", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const profileRef = aliceDb.collection("users").doc(ALICE_UID);

  await assertSucceeds(profileRef.set(validProfilePayload(ALICE_UID)));
  await assertSucceeds(profileRef.get());

  // Cannot list all users
  await assertFails(aliceDb.collection("users").get());

  // Allowed preference update
  await assertSucceeds(
    profileRef.update({
      language: "ENGLISH",
      biometricEnabled: false,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost field / privilege escalation (planTier cannot be updated by client)
  await assertFails(
    profileRef.update({
      planTier: "PRO",
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // Reject immutable createdAt modification
  await assertFails(
    profileRef.update({
      createdAt: new Date(Date.now() - 200),
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // Reject future timestamp
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("password_entries")
      .doc("pw_future")
      .set(validPasswordPayload(ALICE_UID, new Date(Date.now() + 60000)))
  );

  // DPDP erasure delete succeeds
  await assertSucceeds(profileRef.delete());
});

test("Password & Document entries: owner CRUD succeeds, extra @DocumentId 'id' fails, cross-user fails", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();

  const pwRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("password_entries")
    .doc("pw_1");

  await assertSucceeds(pwRef.set(validPasswordPayload(ALICE_UID)));
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("password_entries").get()
  );
  await assertSucceeds(
    pwRef.update({
      category: "OTHER",
      encryptedPayload: "dXBkYXRlZENpcGhlcnRleHQxMjM0NTY3ODkw",
      ivBase64: "OTk5OTg4ODc3NzY2",
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // Reject document containing @DocumentId 'id' field
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("password_entries")
      .doc("pw_with_id")
      .set({
        id: "pw_with_id",
        ...validPasswordPayload(ALICE_UID),
      })
  );

  // Document photo entry with optional expiryEpochMillis omitted
  const docPayloadNoExpiry = validDocumentPayload(ALICE_UID);
  delete docPayloadNoExpiry.expiryEpochMillis;
  const docRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("document_entries")
    .doc("doc_1");
  await assertSucceeds(docRef.set(docPayloadNoExpiry));
  await assertSucceeds(
    docRef.update({
      expiryEpochMillis: 1950000000000,
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // Cross-user isolation: Bob cannot read, list, update, or delete Alice's data
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("password_entries").get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("password_entries")
      .doc("pw_1")
      .get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("document_entries")
      .doc("doc_1")
      .delete()
  );
});
