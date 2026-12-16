import test, { after, before, beforeEach } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  assertFails,
  assertSucceeds,
  initializeTestEnvironment,
} from "@firebase/rules-unit-testing";
import {
  Timestamp,
  collection,
  doc,
  getDoc,
  getDocs,
  serverTimestamp,
  setDoc,
  updateDoc,
} from "firebase/firestore";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RULES_PATH = path.resolve(__dirname, "..", "firestore.rules");
const PROJECT_ID = process.env.FIREBASE_PROJECT_ID || "demo-helios-rules-test";

let testEnv;

function validProfile(uid, overrides = {}) {
  return {
    uid,
    displayName: "HELIOS Owner",
    email: "owner@helios.ai",
    photoUrl: "https://example.com/avatar.png",
    createdAt: serverTimestamp(),
    updatedAt: serverTimestamp(),
    ...overrides,
  };
}

function validPreferences(uid, overrides = {}) {
  return {
    uid,
    cloudEnabled: false,
    allowCloudProcessing: false,
    allowUnclassifiedInCloud: false,
    preferredCloudModelId: "gemini-3.5-flash-lite",
    updatedAt: serverTimestamp(),
    ...overrides,
  };
}

before(async () => {
  const hostPort = process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8080";
  const [host, portStr] = hostPort.split(":");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules: fs.readFileSync(RULES_PATH, "utf8"),
      host,
      port: Number(portStr),
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  await testEnv.clearFirestore();
});

test("1-3. unauthenticated user cannot read profile, create profile, or read preferences", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = ctx.firestore();
    await setDoc(doc(adminDb, "users", "userA"), {
      uid: "userA",
      displayName: "Alice",
      createdAt: Timestamp.now(),
      updatedAt: Timestamp.now(),
    });
    await setDoc(doc(adminDb, "users", "userA", "settings", "cloud_preferences"), {
      uid: "userA",
      cloudEnabled: false,
      allowCloudProcessing: false,
      allowUnclassifiedInCloud: false,
      preferredCloudModelId: "",
      updatedAt: Timestamp.now(),
    });
  });

  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(getDoc(doc(unauthDb, "users", "userA")));
  await assertFails(setDoc(doc(unauthDb, "users", "userA"), validProfile("userA")));
  await assertFails(
    getDoc(doc(unauthDb, "users", "userA", "settings", "cloud_preferences"))
  );
});

test("4-7. user A cannot read or modify user B profile or preferences, nor list users", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = ctx.firestore();
    await setDoc(doc(adminDb, "users", "userB"), {
      uid: "userB",
      displayName: "Bob",
      createdAt: Timestamp.now(),
      updatedAt: Timestamp.now(),
    });
    await setDoc(doc(adminDb, "users", "userB", "settings", "cloud_preferences"), {
      uid: "userB",
      cloudEnabled: false,
      allowCloudProcessing: false,
      allowUnclassifiedInCloud: false,
      preferredCloudModelId: "",
      updatedAt: Timestamp.now(),
    });
  });

  const userADb = testEnv.authenticatedContext("userA").firestore();
  await assertFails(getDoc(doc(userADb, "users", "userB")));
  await assertFails(updateDoc(doc(userADb, "users", "userB"), { displayName: "Hacked", updatedAt: serverTimestamp() }));
  await assertFails(
    getDoc(doc(userADb, "users", "userB", "settings", "cloud_preferences"))
  );
  await assertFails(
    setDoc(
      doc(userADb, "users", "userB", "settings", "cloud_preferences"),
      validPreferences("userB")
    )
  );
  await assertFails(getDocs(collection(userADb, "users")));
});

test("8-11. authenticated owner can create, read, and update profile and cloud_preferences", async () => {
  const userADb = testEnv.authenticatedContext("userA").firestore();
  const profileRef = doc(userADb, "users", "userA");
  const prefsRef = doc(userADb, "users", "userA", "settings", "cloud_preferences");

  await assertSucceeds(setDoc(profileRef, validProfile("userA")));
  const snap = await assertSucceeds(getDoc(profileRef));
  assert.equal(snap.exists(), true);
  assert.equal(snap.data().uid, "userA");

  await assertSucceeds(
    updateDoc(profileRef, {
      displayName: "Updated Owner",
      updatedAt: serverTimestamp(),
    })
  );

  await assertSucceeds(setDoc(prefsRef, validPreferences("userA")));
  await assertSucceeds(
    updateDoc(prefsRef, {
      cloudEnabled: true,
      allowCloudProcessing: true,
      updatedAt: serverTimestamp(),
    })
  );
  const prefsSnap = await assertSucceeds(getDoc(prefsRef));
  assert.equal(prefsSnap.data().cloudEnabled, true);
});

test("12-18. unknown fields, bad types, excessive lengths, UID mismatch, createdAt change, bad updatedAt, missing required fields, and unauthorized paths rejected", async () => {
  const userADb = testEnv.authenticatedContext("userA").firestore();
  const profileRef = doc(userADb, "users", "userA");
  const prefsRef = doc(userADb, "users", "userA", "settings", "cloud_preferences");

  // 12. Unknown / privilege-escalation fields rejected
  await assertFails(
    setDoc(profileRef, validProfile("userA", { isAdmin: true, role: "admin" }))
  );
  await assertFails(
    setDoc(prefsRef, validPreferences("userA", { cloudBaseUrl: "https://evil.example" }))
  );

  // 13. Incorrect field types rejected
  await assertFails(setDoc(profileRef, validProfile("userA", { displayName: 12345 })));
  await assertFails(
    setDoc(prefsRef, validPreferences("userA", { cloudEnabled: "true" }))
  );

  // 14. Excessive string lengths rejected
  await assertFails(
    setDoc(profileRef, validProfile("userA", { displayName: "a".repeat(101) }))
  );
  await assertFails(
    setDoc(profileRef, validProfile("userA", { email: "a".repeat(255) }))
  );
  await assertFails(
    setDoc(profileRef, validProfile("userA", { photoUrl: "a".repeat(1025) }))
  );
  await assertFails(
    setDoc(
      prefsRef,
      validPreferences("userA", { preferredCloudModelId: "m".repeat(101) })
    )
  );

  // 15. UID mismatch rejected
  await assertFails(setDoc(profileRef, validProfile("userB")));
  await assertFails(setDoc(prefsRef, validPreferences("userB")));

  // Create baseline valid profile so update checks can run
  await assertSucceeds(setDoc(profileRef, validProfile("userA")));

  // 16. createdAt modification rejected
  await assertFails(
    updateDoc(profileRef, {
      createdAt: Timestamp.fromMillis(1_000_000),
      updatedAt: serverTimestamp(),
    })
  );

  // 17. Client-forged updatedAt (!= request.time) rejected
  await assertFails(
    updateDoc(profileRef, {
      displayName: "Tamper Time",
      updatedAt: Timestamp.fromMillis(1_000_000),
    })
  );

  // 18. Missing required fields rejected
  await assertFails(
    setDoc(prefsRef, {
      uid: "userA",
      cloudEnabled: true,
      updatedAt: serverTimestamp(),
    })
  );

  // Disallowed chat upload collection rejected by default-deny
  await assertFails(
    setDoc(doc(userADb, "users", "userA", "messages", "msg1"), { text: "nope" })
  );
});
