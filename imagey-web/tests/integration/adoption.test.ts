import { Page } from "@playwright/test";
import { test, expect } from "./fixtures";
import {
  clearLocalStorage,
  loginAsMary,
  MARY_ID,
  prepareMarysContactRequests,
  prepareMarysDocuments,
  prepareMarysLogin,
  provider,
  runningPactRequests,
  setupMockServer,
} from "./setup";
import type { adoptionRepository } from "../../src/contact/AdoptionRepository";
import type * as accountDeletionNotice from "../../src/api/accountDeletionNotice";

declare global {
  interface Window {
    adoptionRepository: typeof adoptionRepository;
    accountDeletionNotice: typeof accountDeletionNotice;
  }
}

test.beforeEach("Clear local storage", async ({ page }) => {
  await clearLocalStorage(page);
});

const ALICE = "10ad1cce-816b-4e12-b94d-7ef824c0d162";
const LAURA = "7f53a4ea-58b7-4bbf-b94d-f2038752d5b6";
const CHAT = "chat-mary";

async function prepareLogin(page: Page) {
  await prepareMarysLogin(page);
  await prepareMarysContactRequests();
  const pact = await prepareMarysDocuments();
  return pact;
}

test("mary takes over a chat of alice, who is deleting her account", async ({
  page,
}) => {
  // Given
  await prepareLogin(page);
  await provider
    .addInteraction()
    .given("mary is signed in with her first device")
    .given("alice is deleting her account and mary is a member of her chat")
    .uponReceiving("a request of mary to adopt a chat of alice")
    .withRequest("POST", `/users/${MARY_ID}/documents/${CHAT}/adoption`, (r) =>
      r
        .headers({
          "Content-Type": "application/json",
          Accept: "application/json",
        })
        .jsonBody({ from: ALICE }),
    )
    .willRespondWith(200)
    .executeTest(async (mockServer) => {
      await setupMockServer(page, mockServer);
      await loginAsMary(page);
      await expect(page.getByAltText("beach-1836467_1920.jpg")).toBeVisible({
        timeout: 10_000,
      });

      // When
      const result = await page.evaluate(
        ([user, chat, from]) =>
          window.adoptionRepository.adopt(user, chat, from),
        [MARY_ID, CHAT, ALICE],
      );

      // Then
      expect(result).toEqual({ adopted: true });
      await expect.poll(() => runningPactRequests).toBe(0);
    });
});

test("mary is told who got a chat first", async ({ page }) => {
  // Given
  await prepareLogin(page);
  await provider
    .addInteraction()
    .given("mary is signed in with her first device")
    .given("alice is deleting her account and laura adopted the chat")
    .uponReceiving("a request of mary to adopt a chat laura adopted already")
    .withRequest("POST", `/users/${MARY_ID}/documents/${CHAT}/adoption`, (r) =>
      r
        .headers({
          "Content-Type": "application/json",
          Accept: "application/json",
        })
        .jsonBody({ from: ALICE }),
    )
    .willRespondWith(409, (r) =>
      r.headers({ "Content-Type": "application/json" }).jsonBody({
        owner: LAURA,
      }),
    )
    .executeTest(async (mockServer) => {
      await setupMockServer(page, mockServer);
      await loginAsMary(page);
      await expect(page.getByAltText("beach-1836467_1920.jpg")).toBeVisible({
        timeout: 10_000,
      });

      // When
      const result = await page.evaluate(
        ([user, chat, from]) =>
          window.adoptionRepository.adopt(user, chat, from),
        [MARY_ID, CHAT, ALICE],
      );

      // Then
      expect(result).toEqual({ adopted: false, owner: LAURA });
      await expect.poll(() => runningPactRequests).toBe(0);
    });
});

test("a failing adoption is reported", async ({ page }) => {
  // Given
  const pact = await prepareLogin(page);
  await pact.executeTest(async (mockServer) => {
    await setupMockServer(page, mockServer);
    await loginAsMary(page);
    await expect(page.getByAltText("beach-1836467_1920.jpg")).toBeVisible({
      timeout: 10_000,
    });
    await page.route("**/adoption", (route) => route.fulfill({ status: 500 }));

    // When
    const status = await page.evaluate(
      ([user, chat, from]) =>
        window.adoptionRepository
          .adopt(user, chat, from)
          .then(() => 0)
          .catch((e) => e.status as number),
      [MARY_ID, CHAT, ALICE],
    );

    // Then
    expect(status).toBe(500);
  });
});

test("a read that carries the Account-Deletion header is noticed", async ({
  page,
}) => {
  // Given
  const pact = await prepareLogin(page);
  await pact.executeTest(async (mockServer) => {
    await setupMockServer(page, mockServer);
    await loginAsMary(page);
    await expect(page.getByAltText("beach-1836467_1920.jpg")).toBeVisible({
      timeout: 10_000,
    });

    // When: the notice of one's own tree is ignored by the watcher, so it does not start a takeover
    const notices = await page.evaluate((user) => {
      const { inspectResponse, accountDeletionNotices } =
        window.accountDeletionNotice;
      inspectResponse(
        `/users/${user}/documents/x`,
        new Response(null, {
          headers: { "Account-Deletion": "2027-01-20T10:00:00Z" },
        }),
      );
      inspectResponse(`/users/${user}/documents/y`, new Response(null));
      return accountDeletionNotices();
    }, MARY_ID);

    // Then
    expect(notices).toEqual({ [MARY_ID]: "2027-01-20T10:00:00Z" });
  });
});
