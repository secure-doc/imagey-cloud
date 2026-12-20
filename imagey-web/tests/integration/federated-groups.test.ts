import { Page, Route } from "@playwright/test";
import { test, expect } from "./fixtures";
import type {} from "../../src/main";
import {
  aesGcmDecrypt,
  aesGcmEncrypt,
  clearLocalStorage,
  encryptedDocument,
  encryptKeyEnvelope,
  generateAesGcmKeyJwk,
  loginAsMaryAt,
  messageId,
  messageTimestamp,
  MARY_ID,
  routeGeneratedDocument,
  routeMarysAuth,
  TestData,
} from "./setup";

// Groups with members on other servers (ADR 0019 amendment, F9). Mary has her account on the own
// server; alice has hers at A, where the chat of the two lives. A is stubbed with page.route: a
// foreign origin does not belong into a Pact contract (AGENTS.md); the calls to the own server
// that are not new are contracts elsewhere (groups.test.ts).

const A = "https://a.test";
const ALICE_A = "alice-on-a"; // alice's id at A
const MARY_A = "mary-on-a"; // mary's id at A
const CAROL_A = "carol-on-a"; // another member of alice's group, only known by name
const ALICE_B = "alice-on-b"; // alice's id on the own server
const CHAT = "chat-alice-mary";
const GROUP = "group-team";
const ALICE_PP = "alices-public-profile";
const MARY_ADDRESS = "mary@imagey.cloud";
const OWN_PP = "marys-own-public-profile";
const CAROL_COPY = "carols-profile-copy";
const CHATS_ID = TestData.mary.settings!.chats;
const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Expose-Headers": "Location, ETag, Last-Modified",
};

test.beforeEach("Clear local storage", async ({ page }) => {
  await clearLocalStorage(page);
});

interface Contact {
  userId: string;
  chatId: string;
  owner: string;
  name: string;
  profileRevision: string;
  email?: string;
  chatOrigin?: string;
  self?: { userId: string; address: string };
  localUserId?: string;
}

const alice = (more: Partial<Contact> = {}): Contact => ({
  userId: ALICE_A,
  chatId: CHAT,
  owner: ALICE_A,
  name: "Alice",
  profileRevision: "",
  email: "alice@a.test",
  chatOrigin: A,
  self: { userId: MARY_A, address: MARY_ADDRESS },
  localUserId: ALICE_B,
  ...more,
});

interface Seen {
  method: string;
  url: string;
  headers: Record<string, string>;
  body: string | null;
  buffer: Buffer | null;
}

async function seen(route: Route): Promise<Seen> {
  const request = route.request();
  return {
    method: request.method(),
    url: request.url(),
    headers: await request.allHeaders(),
    body: request.postData(),
    buffer: request.postDataBuffer(),
  };
}

const text = (key: JsonWebKey, content: string) =>
  aesGcmEncrypt(key, new TextEncoder().encode(content)).then((b) =>
    b.toString("base64"),
  );

interface Story {
  contact?: Contact;
  // The groups already in mary's chat list.
  groups?: object[];
  // Whether mary owns the group (on the own server) - else alice does (at A).
  owned?: boolean;
  // The messages of the group (at A, or on the own server if owned).
  groupMessages?: { sender: string; content: string }[];
  // The members of mary's own group, if more than herself.
  members?: string[];
  // Mary has joined alice's group at A, with an entry that does not know her address there
  // (her chat with alice is local).
  joinedWithoutAddress?: boolean;
  // Alice invites mary through their local chat into her group at A; `address` is what the
  // invitation says mary is registered under there.
  localChat?: { address?: string; registeredAs?: string };
  // The key entry of mary for alice's group at A is refused once (a failing join).
  groupKeyFailsOnce?: boolean;
  // The server the invitation in the chat names for the group.
  invitationOrigin?: string;
  // F10: the copy of mary's public profile that she attached to the group at A earlier, and the
  // revision of the profile it was made from (the joinedWithoutAddress entry).
  profileCopy?: { documentId: string; revision: string; announced?: boolean };
  // F10: mary has a profile copy in ANOTHER group at A (same revision) - the opened group has none.
  copyInOtherGroup?: boolean;
  // F10: the answer of A to an attached document.
  attachStatus?: number;
  // F10: mary has a name, so a copy of her public profile makes sense; its current revision.
  ownProfileRevision?: string | null;
  // F10: carol, a member from another server, announced a copy of her public profile.
  carolsCopy?: boolean;
  // F10: the name in mary's public profile (default "Mary").
  ownProfileName?: string;
}

// Everything the app asks the own server and A for. Returns what was seen.
async function routeStory(page: Page, story: Story = {}) {
  const {
    contact = alice(),
    groups = [],
    owned = false,
    groupMessages = [],
    invitationOrigin,
    members,
    joinedWithoutAddress = false,
    localChat,
    groupKeyFailsOnce = false,
    profileCopy,
    copyInOtherGroup = false,
    attachStatus,
    ownProfileRevision = null,
    carolsCopy = false,
    ownProfileName = "Mary",
  } = story;
  const own = {
    keyEntries: [] as Seen[],
    principals: [] as Seen[],
    groupPuts: [] as Buffer[],
    chatsPuts: [] as Buffer[],
    messages: [] as Seen[],
    assertions: [] as Seen[],
  };
  const remote = {
    sessions: [] as Seen[],
    groupDocument: [] as Seen[],
    groupMessages: [] as Seen[],
    posts: [] as Seen[],
    profile: [] as Seen[],
    attached: [] as Seen[],
    copyReads: [] as Seen[],
  };
  const settingsKey = TestData.mary.settingsKey!;
  const chatsKey = await generateAesGcmKeyJwk();
  const chatKey = await generateAesGcmKeyJwk();
  const groupKey = await generateAesGcmKeyJwk();
  const ppKey = await generateAesGcmKeyJwk();
  let chatsContent = await encryptedDocument(chatsKey, {
    type: "chatList",
    name: "Chats",
    contacts: [
      joinedWithoutAddress || localChat
        ? alice({
            chatOrigin: undefined,
            self: undefined,
            localUserId: undefined,
            userId: "alice-local",
            owner: MARY_ID,
            ...(localChat
              ? { profileHome: { origin: A, userId: ALICE_A } }
              : {}),
          })
        : contact,
    ],
    groups: joinedWithoutAddress
      ? [
          {
            groupId: GROUP,
            owner: ALICE_A,
            name: "Team",
            groupKey,
            chatOrigin: A,
            self: { userId: MARY_A },
            ...(profileCopy ? { profileCopy } : {}),
          },
          ...(copyInOtherGroup
            ? [
                {
                  groupId: "group-other",
                  owner: ALICE_A,
                  name: "Other",
                  groupKey,
                  chatOrigin: A,
                  self: { userId: MARY_A },
                  profileCopy: {
                    documentId: "copy-in-other",
                    revision: '"pp-1"',
                  },
                },
              ]
            : []),
        ]
      : groups,
  });
  let chatsRevision = 1;

  await routeMarysAuth(page);
  await page.route(
    `**/users/${MARY_ID}/documents/${CHATS_ID}`,
    async (route) => {
      if (route.request().method() === "PUT") {
        chatsContent = route.request().postDataBuffer()!;
        own.chatsPuts.push(chatsContent);
        chatsRevision++;
        await route.fulfill({
          status: 204,
          headers: { ETag: `"chats-${chatsRevision}"` },
        });
        return;
      }
      await route.fulfill({
        status: 200,
        headers: { ETag: `"chats-${chatsRevision}"` },
        contentType: "application/octet-stream",
        body: chatsContent,
      });
    },
  );
  await page.route(
    `**/users/${MARY_ID}/documents/${CHATS_ID}/keys/${MARY_ID}`,
    async (route) =>
      route.fulfill({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(chatsKey, settingsKey) },
      }),
  );
  await page.route(`**/users/${MARY_ID}/contact-requests`, (route) =>
    route.fulfill({ status: 200, json: [] }),
  );
  await page.route(
    new RegExp(`/users/${MARY_ID}/federation-assertions$`),
    async (route) => {
      own.assertions.push(await seen(route));
      // the assertion says which address it is for, so that A can tell them apart
      const email = JSON.parse(route.request().postData() ?? "{}").email;
      await route.fulfill({ status: 200, json: { assertion: email } });
    },
  );
  await page.route(`**/users/${MARY_ID}/foreign-principals`, async (route) => {
    own.principals.push(await seen(route));
    await route.fulfill({ status: 200, json: { userId: ALICE_B } });
  });
  if (ownProfileRevision !== null) {
    // mary's private profile and her public profile, as the profile copy reads them
    const profileId = TestData.mary.settings!.profile;
    const profileKey = await generateAesGcmKeyJwk();
    const publicKey = await generateAesGcmKeyJwk();
    const profileContent = await encryptedDocument(profileKey, {
      type: "profile",
      name: "Profile",
      emails: [MARY_ADDRESS],
      publicProfileId: OWN_PP,
    });
    const publicContent = await encryptedDocument(publicKey, {
      type: "publicProfile",
      name: ownProfileName,
    });
    await routeGeneratedDocument(
      page,
      profileId,
      profileContent,
      MARY_ID,
      await encryptKeyEnvelope(profileKey, settingsKey),
    );
    await page.route(`**/users/${MARY_ID}/documents/${OWN_PP}`, (route) =>
      route.fulfill({
        status: 200,
        headers: { ETag: ownProfileRevision },
        contentType: "application/octet-stream",
        body: publicContent,
      }),
    );
    await page.route(
      `**/users/${MARY_ID}/documents/${OWN_PP}/keys/${profileId}`,
      async (route) =>
        route.fulfill({
          status: 200,
          json: { sharedKey: await encryptKeyEnvelope(publicKey, profileKey) },
        }),
    );
  }
  await page.route(
    new RegExp(`/users/${MARY_ID}/documents/[^/]+/keys$`),
    async (route) => {
      own.keyEntries.push(await seen(route));
      await route.fulfill({ status: 200 });
    },
  );

  // mary's own group (owned story): the document, its key under her chats key, its messages.
  const groupMetadata = {
    type: "group",
    name: "Team",
    members: owned ? (members ?? [MARY_ID]) : [ALICE_A, MARY_A, CAROL_A],
    publicProfiles: owned ? {} : { [ALICE_A]: ALICE_PP },
    ...(owned ? {} : { memberNames: { [CAROL_A]: "Carol" } }),
  };
  const groupContent = await encryptedDocument(groupKey, groupMetadata);
  let groupRevision = 1;
  await page.route(`**/users/${MARY_ID}/documents/${GROUP}`, async (route) => {
    if (route.request().method() === "PUT") {
      own.groupPuts.push(route.request().postDataBuffer()!);
      groupRevision++;
      await route.fulfill({
        status: 204,
        headers: { ETag: `"group-${groupRevision}"` },
      });
      return;
    }
    await route.fulfill({
      status: 200,
      headers: { ETag: `"group-${groupRevision}"` },
      contentType: "application/octet-stream",
      body: groupContent,
    });
  });
  await page.route(
    `**/users/${MARY_ID}/documents/${GROUP}/keys/${CHATS_ID}`,
    async (route) =>
      route.fulfill({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(groupKey, chatsKey) },
      }),
  );
  await page.route(
    new RegExp(`/users/${MARY_ID}/documents/${GROUP}/messages`),
    async (route) => {
      own.messages.push(await seen(route));
      await route.fulfill({ status: 200, json: [] });
    },
  );

  const encrypt = (key: JsonWebKey, list: Story["groupMessages"]) =>
    Promise.all(
      (list ?? []).map(async (m, i) => ({
        id: messageId(i + 1),
        timestamp: messageTimestamp(i + 1),
        sender: m.sender,
        content: await text(key, m.content),
      })),
    );
  const encryptedGroupMessages = await encrypt(groupKey, groupMessages);
  // The 1:1 chat at A carries the invitation (unless mary owns the group).
  const chatMessages = await encrypt(
    chatKey,
    owned
      ? []
      : [
          {
            sender: ALICE_A,
            content: JSON.stringify({
              type: "group-invitation",
              groupId: GROUP,
              owner: ALICE_A,
              name: "Team",
              ...(invitationOrigin ? { origin: invitationOrigin } : {}),
              ...(localChat
                ? {
                    origin: A,
                    ...(localChat.address
                      ? { address: localChat.address }
                      : {}),
                  }
                : {}),
            }),
          },
        ],
  );
  // alice's chat with mary on the own server, in the localChat story
  await page.route(`**/users/${MARY_ID}/documents/${CHAT}`, (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/octet-stream",
      body: chatContentLocal,
    }),
  );
  await page.route(
    `**/users/${MARY_ID}/documents/${CHAT}/keys/${CHATS_ID}`,
    async (route) =>
      route.fulfill({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(chatKey, chatsKey) },
      }),
  );
  await page.route(
    new RegExp(`/users/${MARY_ID}/documents/${CHAT}/messages`),
    (route) =>
      route.fulfill({
        status: 200,
        json: route.request().url().includes("sinceId") ? [] : chatMessages,
      }),
  );
  const chatContentLocal = await encryptedDocument(chatKey, {
    type: "chat",
    name: "Chat",
    publicProfiles: {},
  });
  const chatContent = await encryptedDocument(chatKey, {
    type: "chat",
    name: "Chat",
    publicProfiles: { [MARY_A]: "marys-public-profile", [ALICE_A]: ALICE_PP },
  });
  const carolsKey = await generateAesGcmKeyJwk();
  const carolsContent = await encryptedDocument(carolsKey, {
    type: "publicProfile",
    name: "Carol Copy",
  });
  const profileContent = await encryptedDocument(ppKey, {
    type: "publicProfile",
    name: "Alice",
  });

  let keyRefused = false;
  await page.route(`${A}/**`, async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    if (request.method() === "OPTIONS") {
      await route.fulfill({
        status: 204,
        headers: {
          ...CORS,
          "Access-Control-Allow-Methods": "GET, HEAD, POST, PUT, DELETE",
          "Access-Control-Allow-Headers":
            "authorization, access-path, content-type, prefer, notify, if-match",
        },
      });
      return;
    }
    const respond = (response: Parameters<Route["fulfill"]>[0]) =>
      route.fulfill({ ...response, headers: { ...CORS, ...response.headers } });
    if (path === "/users/federation/sessions") {
      const s = await seen(route);
      remote.sessions.push(s);
      // alice registered mary under her second address only: A knows no mary for the other
      const address =
        localChat?.registeredAs ?? localChat?.address ?? MARY_ADDRESS;
      if (JSON.parse(s.body ?? "{}").assertion !== address) {
        return respond({ status: 403 });
      }
      return respond({
        status: 200,
        json: { token: "guest-token", userId: MARY_A, expiresIn: 900 },
      });
    }
    const documents = `/users/${ALICE_A}/documents`;
    if (path === `${documents}/${CHAT}`) {
      return respond({
        status: 200,
        contentType: "application/octet-stream",
        body: chatContent,
      });
    }
    if (path === `${documents}/${CHAT}/keys/${MARY_A}`) {
      return respond({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(chatKey, chatsKey) },
      });
    }
    if (path === `${documents}/${CHAT}/messages`) {
      const s = await seen(route);
      if (request.method() === "HEAD") {
        return respond({
          status: 200,
          headers: {
            "Last-Modified": new Date(messageTimestamp(1)).toUTCString(),
          },
        });
      }
      if (request.method() === "POST") {
        remote.posts.push(s);
        return respond({
          status: 201,
          headers: { Location: `${path}/${messageId(99)}` },
          json: { timestamp: messageTimestamp(99) },
        });
      }
      return respond({
        status: 200,
        json: url.searchParams.has("sinceId") ? [] : chatMessages,
      });
    }
    // alice's group at A: members read it as guests, with the key entry filed under their id.
    if (path === `${documents}/${GROUP}`) {
      remote.groupDocument.push(await seen(route));
      return respond({
        status: 200,
        headers: { ETag: '"group-1"' },
        contentType: "application/octet-stream",
        body: groupContent,
      });
    }
    if (path === `${documents}/${GROUP}/keys/${MARY_A}`) {
      if (groupKeyFailsOnce && !keyRefused) {
        keyRefused = true;
        return respond({ status: 403 });
      }
      return respond({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(groupKey, chatKey) },
      });
    }
    if (path === `${documents}/${GROUP}/messages`) {
      const s = await seen(route);
      if (request.method() === "HEAD") {
        return respond({ status: 200 });
      }
      if (request.method() === "POST") {
        remote.posts.push(s);
        return respond({
          status: 201,
          headers: { Location: `${path}/${messageId(98)}` },
          json: { timestamp: messageTimestamp(98) },
        });
      }
      remote.groupMessages.push(s);
      return respond({
        status: 200,
        json: url.searchParams.has("sinceId") ? [] : encryptedGroupMessages,
      });
    }
    // what a guest attaches to the group: a document without a folder, in her own tree at A
    if (path === `/users/${MARY_A}/documents` && request.method() === "POST") {
      remote.attached.push(await seen(route));
      if (attachStatus) {
        return respond({ status: attachStatus });
      }
      const id = `copy-${remote.attached.length}`;
      return respond({
        status: 201,
        headers: { Location: `${path}/${id}` },
      });
    }
    // the guest's own copy: reached through the group like anybody else's
    if (
      request.method() === "GET" &&
      path.startsWith(`/users/${MARY_A}/documents/`)
    ) {
      remote.copyReads.push(await seen(route));
      return respond({ status: 404 });
    }
    // carol's copy of her profile, attached to the group: key under the group
    // (alice announces one too in the test that her public profile wins over it)
    const copyOwners = [CAROL_A, ALICE_A];
    if (
      carolsCopy &&
      copyOwners.some((o) => path === `/users/${o}/documents/${CAROL_COPY}`)
    ) {
      return respond({
        status: 200,
        headers: { ETag: '"copy-1"' },
        contentType: "application/octet-stream",
        body: carolsContent,
      });
    }
    if (
      carolsCopy &&
      copyOwners.some(
        (o) => path === `/users/${o}/documents/${CAROL_COPY}/keys/${GROUP}`,
      )
    ) {
      return respond({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(carolsKey, groupKey) },
      });
    }
    // alice's profile, shared into her group: reached with the Access-Path, key under the group.
    if (path === `${documents}/${ALICE_PP}`) {
      remote.profile.push(await seen(route));
      return respond({
        status: 200,
        headers: { ETag: '"pp-1"' },
        contentType: "application/octet-stream",
        body: profileContent,
      });
    }
    if (path === `${documents}/${ALICE_PP}/keys/${MARY_A}`) {
      return respond({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(ppKey, chatKey) },
      });
    }
    if (path === `${documents}/${ALICE_PP}/keys/${GROUP}`) {
      return respond({
        status: 200,
        json: { sharedKey: await encryptKeyEnvelope(ppKey, groupKey) },
      });
    }
    return respond({ status: 404 });
  });
  return {
    own,
    remote,
    ownAssertionAddresses: () =>
      own.assertions.map((a) => JSON.parse(a.body ?? "{}").email),
    groupKey,
    chatKey,
    chatsKey,
    getChats: () => chatsContent,
  };
}

const bubble = (page: Page, content: string) =>
  page.locator("div.elevate", { hasText: content });

test("a group invitation naming a server the contact does not live on is not followed", async ({
  page,
}) => {
  const EVIL = "https://evil.test";
  const seenByEvil: string[] = [];
  await page.route(`${EVIL}/**`, (route) => {
    seenByEvil.push(route.request().url());
    return route.fulfill({ status: 404, headers: CORS });
  });
  const { own, chatsKey } = await routeStory(page, {
    invitationOrigin: EVIL,
  });

  await loginAsMaryAt(page, `/chats/${ALICE_A}`);
  await page.getByRole("button", { name: "Join", exact: true }).click();

  await expect(page.getByRole("button", { name: "Retry" })).toBeVisible();
  expect(seenByEvil).toEqual([]);
  for (const put of own.chatsPuts) {
    const stored = JSON.parse((await aesGcmDecrypt(chatsKey, put)).toString());
    expect(stored.groups ?? []).toEqual([]);
  }
});

test("a group at A joined without a known address is still read after a reload", async ({
  page,
}) => {
  const { remote } = await routeStory(page, {
    joinedWithoutAddress: true,
    groupMessages: [{ sender: CAROL_A, content: "Hi all" }],
  });

  // a deep link: nothing is remembered about the address; the account's own is used
  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect(bubble(page, "Hi all")).toBeVisible();
  expect(remote.sessions.length).toBeGreaterThan(0);
});

test("a contact from A who is a member already is neither invited nor shared with again", async ({
  page,
}) => {
  const { own, remote } = await routeStory(page, {
    // no id of alice here in the entry: it is only known once it is looked up
    contact: alice({ localUserId: undefined }),
    groups: [{ groupId: GROUP, owner: MARY_ID, name: "Team" }],
    owned: true,
    members: [MARY_ID, ALICE_B],
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);
  await page.getByRole("button", { name: "person_add", exact: true }).click();
  await page.getByRole("checkbox", { name: "Alice", exact: true }).check();
  await page.getByRole("button", { name: "Add", exact: true }).click();

  await expect(page.getByText("Already a member: Alice")).toBeVisible();
  expect(own.principals.length).toBeGreaterThan(0);
  expect(own.keyEntries).toEqual([]);
  expect(own.groupPuts).toEqual([]);
  expect(remote.posts).toEqual([]);
});

test("opening the dialog registers nobody on the server", async ({ page }) => {
  const { own } = await routeStory(page, {
    contact: alice({ localUserId: undefined }),
    groups: [{ groupId: GROUP, owner: MARY_ID, name: "Team" }],
    owned: true,
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);
  await page.getByRole("button", { name: "person_add", exact: true }).click();

  await expect(page.getByRole("checkbox", { name: "Alice" })).toBeVisible();
  expect(own.principals).toEqual([]);
});

test("joining is refused if the account is known by another address at that server", async ({
  page,
}) => {
  // alice registered mary under her second address, but a session at A exists already (from
  // alice's profile) under the account's own: only one address is kept per server
  const { own, chatsKey, remote } = await routeStory(page, {
    localChat: {
      address: "mary.second@example.org",
      registeredAs: MARY_ADDRESS,
    },
    groupMessages: [],
  });

  await loginAsMaryAt(page, "/chats/alice-local");
  await expect.poll(() => remote.sessions.length).toBeGreaterThan(0);
  await page.getByRole("button", { name: "Join", exact: true }).click();

  await expect(
    page.getByText(/You are known by another address on that server/),
  ).toBeVisible();
  // asking again would end the same way
  await expect(page.getByRole("button", { name: "Retry" })).toHaveCount(0);
  for (const put of own.chatsPuts) {
    const stored = JSON.parse((await aesGcmDecrypt(chatsKey, put)).toString());
    expect(stored.groups ?? []).toEqual([]);
  }
});

test("a join that fails after the address was taken in leaves nothing behind", async ({
  page,
}) => {
  // alice registered mary under her second address; the first try fails at the group key
  const { remote } = await routeStory(page, {
    localChat: { address: "mary.second@example.org" },
    groupKeyFailsOnce: true,
    groupMessages: [{ sender: CAROL_A, content: "Hi all" }],
  });

  await loginAsMaryAt(page, "/chats/alice-local");
  await page.getByRole("button", { name: "Join", exact: true }).click();
  await expect(page.getByRole("button", { name: "Retry" })).toBeVisible();

  // neither the address nor the session it made stay: the second try is not refused
  await page.getByRole("button", { name: "Retry" }).click();
  await page.getByRole("link", { name: "Open", exact: true }).click();
  await expect(bubble(page, "Hi all")).toBeVisible();
  expect(remote.sessions.length).toBeGreaterThan(1);
});

// ---- F10: contributions of a guest to a group on another server ----

const ROOT_ID = TestData.mary.settings!.documents;
const ROOT_KEY = TestData.mary.documents[0].key!;
const BEACH_ID = "bb66aba3-8338-4ef4-a6f8-43ed0b39ecd3";
const BEACH_KEY = TestData.mary.documents[2].key!;
const BEACH_NAME = "beach-1836467_1920.jpg";

// mary's root folder with the beach image, as the picker loads it, and the image itself.
async function routeOwnBeachImage(page: Page) {
  await routeGeneratedDocument(
    page,
    ROOT_ID,
    await encryptedDocument(ROOT_KEY, {
      type: "folder",
      name: "Documents",
      documents: [
        {
          documentId: BEACH_ID,
          name: BEACH_NAME,
          type: "image",
          mimeType: "image/jpeg",
          mediumImageId: "7468168e-b3a6-49bf-9d1d-4f3f7e1bfef0",
          sharedKey: {
            sharedKey: await encryptKeyEnvelope(BEACH_KEY, ROOT_KEY),
          },
        },
      ],
    }),
    MARY_ID,
    await encryptKeyEnvelope(ROOT_KEY, TestData.mary.settingsKey!),
  );
  await page.route(`**/users/${MARY_ID}/documents/${BEACH_ID}`, (route) =>
    route.fulfill({
      status: 200,
      path: `tests/images/encrypted/${BEACH_ID}/document.enc`,
    }),
  );
  await page.route(
    new RegExp(`/users/${MARY_ID}/documents/${BEACH_ID}/files/[^/]+$`),
    (route) =>
      route.fulfill({
        status: 200,
        path: `tests/images/encrypted/${BEACH_ID}/files/${route.request().url().split("/").pop()}`,
      }),
  );
  await page.route(
    `**/users/${MARY_ID}/documents/${BEACH_ID}/keys/${ROOT_ID}`,
    (route) =>
      route.fulfill({
        status: 200,
        path: `tests/images/encrypted/${BEACH_ID}/keys/${ROOT_ID}.json`,
      }),
  );
}

// The JSON "metadata" part and the file names of an attached document (multipart/form-data).
function attached(upload: Seen) {
  const raw = upload.buffer!.toString("latin1");
  const metadata = JSON.parse(
    /name="metadata"[^\r]*\r\n(?:[^\r]+\r\n)*\r\n(\{.*?\})\r\n--/s.exec(
      raw,
    )![1],
  );
  const files = [...raw.matchAll(/name="files"; filename="([^"]+)"/g)].map(
    (m) => m[1],
  );
  return { metadata, files, hasFolder: raw.includes('name="folder"') };
}

async function decryptedPost(post: Seen, key: JsonWebKey) {
  return JSON.parse(
    (await aesGcmDecrypt(key, Buffer.from(post.body!, "base64"))).toString(),
  );
}

test("a guest shares an image into a group at A as a copy with a new key", async ({
  page,
}) => {
  const { remote, groupKey } = await routeStory(page, {
    joinedWithoutAddress: true,
  });
  await routeOwnBeachImage(page);

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);
  await page.getByRole("button", { name: "attach_file" }).click();
  await page.getByRole("dialog").getByAltText(BEACH_NAME).click();

  // The copy is attached in mary's own tree at A: no folder, bearer of the guest session.
  await expect.poll(() => remote.attached.length).toBe(1);
  const upload = remote.attached[0];
  expect(upload.url).toBe(`${A}/users/${MARY_A}/documents`);
  expect(upload.headers["authorization"]).toBe("Bearer guest-token");
  const { metadata, files, hasFolder } = attached(upload);
  expect(hasFolder).toBe(false);
  expect(metadata.key.issuer).toBe(ALICE_A);
  expect(metadata.key.kid).toBe(GROUP);
  expect(metadata.documentId).not.toBe(BEACH_ID);
  // an image: the original and its two scaled versions, all under new ids
  expect(files).toHaveLength(3);
  expect(files).not.toContain("7468168e-b3a6-49bf-9d1d-4f3f7e1bfef0");
  // the new key is wrapped with the group key, and is not the key of the original
  const copyKey = JSON.parse(
    (
      await aesGcmDecrypt(
        groupKey,
        Buffer.from(metadata.key.sharedKey, "base64"),
      )
    ).toString(),
  );
  expect(copyKey).not.toEqual(BEACH_KEY);
  // the message names the copy on A, without an origin
  await expect.poll(() => remote.posts.length).toBe(1);
  // and the own copy is shown by proving the way through the group, as a guest owns nothing there
  await expect.poll(() => remote.copyReads.length).toBeGreaterThan(0);
  const proof = JSON.parse(
    Buffer.from(
      remote.copyReads[0].headers["access-path"],
      "base64url",
    ).toString(),
  );
  expect(proof.chain.map((hop: { doc: string }) => hop.doc)).toEqual([
    metadata.documentId,
    GROUP,
  ]);
  expect(await decryptedPost(remote.posts[0], groupKey)).toEqual({
    type: "shared-document",
    documentId: metadata.documentId,
    owner: MARY_A,
  });
});

test("a copy that A refuses as too large is reported and not announced", async ({
  page,
}) => {
  const { remote } = await routeStory(page, {
    joinedWithoutAddress: true,
    attachStatus: 413,
  });
  await routeOwnBeachImage(page);

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);
  await page.getByRole("button", { name: "attach_file" }).click();
  await page.getByRole("dialog").getByAltText(BEACH_NAME).click();

  await expect(
    page.getByText("The file is too large for this group"),
  ).toBeVisible();
  expect(remote.posts).toEqual([]);
});

test("a full storage at A is reported, and sending again hides the message", async ({
  page,
}) => {
  await routeStory(page, { joinedWithoutAddress: true, attachStatus: 409 });
  await routeOwnBeachImage(page);

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);
  await page.getByRole("button", { name: "attach_file" }).click();
  await page.getByRole("dialog").getByAltText(BEACH_NAME).click();
  await expect(
    page.getByText("You cannot share more files in this group"),
  ).toBeVisible();

  await page.locator("#chat-input").fill("Hello");
  await page.getByRole("button", { name: "send" }).click();
  await expect(
    page.getByText("You cannot share more files in this group"),
  ).not.toBeVisible();
});

test("any other failure of sharing is reported in general", async ({
  page,
}) => {
  await routeStory(page, { joinedWithoutAddress: true, attachStatus: 403 });
  await routeOwnBeachImage(page);

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);
  await page.getByRole("button", { name: "attach_file" }).click();
  await page.getByRole("dialog").getByAltText(BEACH_NAME).click();

  await expect(page.getByText("Sharing failed")).toBeVisible();
});

test("opening a group at A attaches a copy of the own profile and announces it without push", async ({
  page,
}) => {
  const { remote, groupKey, getChats, chatsKey } = await routeStory(page, {
    joinedWithoutAddress: true,
    ownProfileRevision: '"pp-1"',
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect.poll(() => remote.attached.length).toBe(1);
  expect(attached(remote.attached[0]).metadata.key.kid).toBe(GROUP);
  await expect
    .poll(() => remote.posts.some((p) => p.url.endsWith(`/${GROUP}/messages`)))
    .toBe(true);
  const post = remote.posts.find((p) => p.url.endsWith(`/${GROUP}/messages`))!;
  expect(await decryptedPost(post, groupKey)).toEqual({
    type: "member-profile",
    documentId: attached(remote.attached[0]).metadata.documentId,
  });
  expect(post.headers["notify"]).toBeUndefined();
  // remembered with the revision it was made from
  await expect
    .poll(async () => {
      const stored = JSON.parse(
        (await aesGcmDecrypt(chatsKey, getChats())).toString(),
      );
      return stored.groups[0].profileCopy;
    })
    .toEqual({
      documentId: attached(remote.attached[0]).metadata.documentId,
      revision: '"pp-1"',
      announced: true,
    });
});

test("a current copy of the profile is not made again", async ({ page }) => {
  const { remote } = await routeStory(page, {
    joinedWithoutAddress: true,
    ownProfileRevision: '"pp-1"',
    profileCopy: { documentId: "old-copy", revision: '"pp-1"' },
    groupMessages: [{ sender: CAROL_A, content: "Hi all" }],
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect(bubble(page, "Hi all")).toBeVisible();
  expect(remote.attached).toEqual([]);
});

test("a changed profile gets a new copy, the old one is left alone", async ({
  page,
}) => {
  const { remote, getChats, chatsKey } = await routeStory(page, {
    joinedWithoutAddress: true,
    ownProfileRevision: '"pp-2"',
    profileCopy: { documentId: "old-copy", revision: '"pp-1"' },
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect.poll(() => remote.attached.length).toBe(1);
  expect(remote.attached.every((a) => a.method === "POST")).toBe(true);
  await expect
    .poll(async () => {
      const stored = JSON.parse(
        (await aesGcmDecrypt(chatsKey, getChats())).toString(),
      );
      return stored.groups[0].profileCopy;
    })
    .toEqual({
      documentId: attached(remote.attached[0]).metadata.documentId,
      revision: '"pp-2"',
      announced: true,
    });
});

test("a copy that was attached but not announced is announced without a second copy", async ({
  page,
}) => {
  const { remote, groupKey, getChats, chatsKey } = await routeStory(page, {
    joinedWithoutAddress: true,
    ownProfileRevision: '"pp-1"',
    profileCopy: {
      documentId: "half-done",
      revision: '"pp-1"',
      announced: false,
    },
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect
    .poll(() => remote.posts.some((p) => p.url.endsWith(`/${GROUP}/messages`)))
    .toBe(true);
  const post = remote.posts.find((p) => p.url.endsWith(`/${GROUP}/messages`))!;
  expect(await decryptedPost(post, groupKey)).toEqual({
    type: "member-profile",
    documentId: "half-done",
  });
  expect(remote.attached).toEqual([]);
  await expect
    .poll(async () => {
      const stored = JSON.parse(
        (await aesGcmDecrypt(chatsKey, getChats())).toString(),
      );
      return stored.groups[0].profileCopy;
    })
    .toEqual({
      documentId: "half-done",
      revision: '"pp-1"',
      announced: true,
    });
});

test("a copy made for another group does not count: every group gets its own", async ({
  page,
}) => {
  const { remote, getChats, chatsKey } = await routeStory(page, {
    joinedWithoutAddress: true,
    ownProfileRevision: '"pp-1"',
    copyInOtherGroup: true,
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect.poll(() => remote.attached.length).toBe(1);
  expect(attached(remote.attached[0]).metadata.key.kid).toBe(GROUP);
  await expect
    .poll(async () => {
      const stored = JSON.parse(
        (await aesGcmDecrypt(chatsKey, getChats())).toString(),
      );
      return stored.groups.map(
        (g: { groupId: string; profileCopy?: { documentId: string } }) => [
          g.groupId,
          g.profileCopy?.documentId,
        ],
      );
    })
    .toEqual([
      [GROUP, attached(remote.attached[0]).metadata.documentId],
      ["group-other", "copy-in-other"],
    ]);
});

test("a profile without name and avatar gets no copy", async ({ page }) => {
  const { remote } = await routeStory(page, {
    joinedWithoutAddress: true,
    ownProfileRevision: '"pp-1"',
    ownProfileName: "",
    groupMessages: [{ sender: CAROL_A, content: "Hi all" }],
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect(bubble(page, "Hi all")).toBeVisible();
  expect(remote.attached).toEqual([]);
});

test("a member from another server shows with the name of his profile copy", async ({
  page,
}) => {
  await routeStory(page, {
    joinedWithoutAddress: true,
    carolsCopy: true,
    groupMessages: [
      {
        sender: CAROL_A,
        content: JSON.stringify({
          type: "member-profile",
          documentId: CAROL_COPY,
        }),
      },
      { sender: CAROL_A, content: "Hi all" },
    ],
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect(bubble(page, "Hi all")).toBeVisible();
  // the name of the copy wins over the name the group's owner wrote down
  await expect(bubble(page, "Hi all").getByText("Carol Copy")).toBeVisible();
  // the announcement is no message of the conversation
  await expect(page.getByText("member-profile")).toHaveCount(0);
  await expect(page.locator("div.elevate")).toHaveCount(1);
});

test("the public profile in the group wins over a profile copy of the same member", async ({
  page,
}) => {
  await routeStory(page, {
    joinedWithoutAddress: true,
    carolsCopy: true,
    groupMessages: [
      {
        sender: ALICE_A,
        content: JSON.stringify({
          type: "member-profile",
          documentId: CAROL_COPY,
        }),
      },
      { sender: ALICE_A, content: "Hi all" },
    ],
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect(bubble(page, "Hi all")).toBeVisible();
  await expect(bubble(page, "Hi all").getByText("Alice")).toBeVisible();
  await expect(page.getByText("Carol Copy")).toHaveCount(0);
});

test("a member-profile message with an invalid document id is shown as text", async ({
  page,
}) => {
  const content = JSON.stringify({
    type: "member-profile",
    documentId: "../../x",
  });
  await routeStory(page, {
    joinedWithoutAddress: true,
    groupMessages: [{ sender: CAROL_A, content }],
  });

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);

  await expect(page.getByText(content)).toBeVisible();
});

test("every share makes a copy of its own, with its own id, key and files", async ({
  page,
}) => {
  const { remote } = await routeStory(page, { joinedWithoutAddress: true });
  await routeOwnBeachImage(page);

  await loginAsMaryAt(page, `/chats/groups/${GROUP}`);
  for (const count of [1, 2]) {
    await page.getByRole("button", { name: "attach_file" }).click();
    await page.getByRole("dialog").getByAltText(BEACH_NAME).click();
    await expect.poll(() => remote.attached.length).toBe(count);
  }

  const [first, second] = remote.attached.map(attached);
  expect(second.metadata.documentId).not.toBe(first.metadata.documentId);
  expect(second.metadata.key.sharedKey).not.toBe(first.metadata.key.sharedKey);
  expect(second.files.some((f) => first.files.includes(f))).toBe(false);
});
