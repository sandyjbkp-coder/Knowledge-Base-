const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const DATABASE_ID = "ai-studio-android-knowledg-f8df32e1-d2b2-4d3c-9236-c0c88c213bc6";
const ALICE_UID = "alice_uid_001";
const BOB_UID = "bob_uid_002";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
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

function validDocPayload(uid, now = new Date(Date.now() - 2000)) {
  return {
    userId: uid,
    title: "Architecture Spec",
    fileName: "architecture.md",
    mimeType: "text/markdown",
    contentPreview: "Local-first RAG pipeline using TF-IDF embeddings.",
    rawContent: "Local-first RAG pipeline using TF-IDF embeddings and cosine similarity.",
    chunkCount: 1,
    wordCount: 9,
    fileSizeBytes: 72,
    createdAt: now,
    updatedAt: now,
  };
}

function validChunkPayload(uid, docId, now = new Date(Date.now() - 2000)) {
  return {
    userId: uid,
    documentId: docId,
    documentTitle: "Architecture Spec",
    chunkIndex: 0,
    content: "Local-first RAG pipeline using TF-IDF embeddings and cosine similarity.",
    tokenCount: 9,
    createdAt: now,
  };
}

function validThreadPayload(uid, now = new Date(Date.now() - 2000)) {
  return {
    userId: uid,
    title: "RAG Architecture Q&A",
    lastMessagePreview: "How does TF-IDF ranking work?",
    messageCount: 1,
    createdAt: now,
    updatedAt: now,
  };
}

function validMessagePayload(uid, threadId, now = new Date(Date.now() - 2000)) {
  return {
    userId: uid,
    threadId,
    role: "assistant",
    content: "TF-IDF ranks chunks by term frequency times inverse document frequency.",
    verified: true,
    sources: [
      {
        documentId: "doc_1",
        documentTitle: "Architecture Spec",
        chunkIndex: 0,
        score: 0.72,
        excerpt: "Local-first RAG pipeline using TF-IDF embeddings.",
      },
    ],
    createdAt: now,
  };
}

test("Unauthenticated user cannot read or write documents, chunks, threads, or messages", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/documents`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/documents`).doc("doc_1").set(validDocPayload(ALICE_UID)));
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/chunks`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/threads`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/threads/t_1/messages`).get());
});

test("Owner can atomically create document + chunk in batch, query them, partially update, and delete", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const docRef = aliceDb.collection(`users/${ALICE_UID}/documents`).doc("doc_1");
  const chunkRef = aliceDb.collection(`users/${ALICE_UID}/chunks`).doc("chunk_1");

  const batch = aliceDb.batch();
  batch.set(docRef, validDocPayload(ALICE_UID));
  batch.set(chunkRef, validChunkPayload(ALICE_UID, "doc_1"));
  await assertSucceeds(batch.commit());

  await assertSucceeds(aliceDb.collection(`users/${ALICE_UID}/documents`).get());
  await assertSucceeds(aliceDb.collection(`users/${ALICE_UID}/chunks`).where("documentId", "==", "doc_1").get());

  // Partial update on mutable fields
  await assertSucceeds(
    docRef.update({
      title: "Updated Spec",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject immutable field tampering
  await assertFails(
    docRef.update({
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost field / @DocumentId 'id' leakage
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/documents`).doc("doc_2").set({
      ...validDocPayload(ALICE_UID),
      id: "doc_2",
    })
  );

  // Reject future timestamp
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/documents`).doc("doc_3").set(
      validDocPayload(ALICE_UID, new Date(Date.now() + 60000))
    )
  );

  await assertSucceeds(chunkRef.delete());
  await assertSucceeds(docRef.delete());
});

test("Orphaned chunk without existing parent document is rejected", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/chunks`).doc("orphan_1").set(
      validChunkPayload(ALICE_UID, "nonexistent_doc")
    )
  );
});

test("Owner can create thread and append immutable messages with citations", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const threadRef = aliceDb.collection(`users/${ALICE_UID}/threads`).doc("thread_1");
  const msgRef = threadRef.collection("messages").doc("msg_1");

  await assertSucceeds(threadRef.set(validThreadPayload(ALICE_UID)));
  await assertSucceeds(msgRef.set(validMessagePayload(ALICE_UID, "thread_1")));
  await assertSucceeds(threadRef.collection("messages").get());

  // Messages are immutable (update forbidden)
  await assertFails(msgRef.update({ content: "tampered" }));

  // Invalid role rejected
  await assertFails(
    threadRef.collection("messages").doc("msg_bad").set({
      ...validMessagePayload(ALICE_UID, "thread_1"),
      role: "system",
    })
  );

  // Thread update allowed for metadata
  await assertSucceeds(
    threadRef.update({
      lastMessagePreview: "TF-IDF ranks chunks...",
      messageCount: 2,
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

test("Cross-user isolation prevents Bob from reading or modifying Alice's knowledge base", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const adminDb = context.firestore();
    await adminDb.collection(`users/${ALICE_UID}/documents`).doc("doc_1").set(validDocPayload(ALICE_UID));
    await adminDb.collection(`users/${ALICE_UID}/threads`).doc("thread_1").set(validThreadPayload(ALICE_UID));
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection(`users/${ALICE_UID}/documents`).get());
  await assertFails(bobDb.collection(`users/${ALICE_UID}/documents`).doc("doc_1").get());
  await assertFails(bobDb.collection(`users/${ALICE_UID}/documents`).doc("doc_1").delete());
  await assertFails(bobDb.collection(`users/${ALICE_UID}/threads`).get());
  await assertFails(bobDb.collection(`users/${ALICE_UID}/threads`).doc("thread_1").update({ title: "Hijacked" }));
});
