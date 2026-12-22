import { Page } from "@playwright/test";
import { MatchersV2 as Matchers } from "@pact-foundation/pact";
import { test, expect } from "./fixtures";
import {
  clearLocalStorage,
  loginAsMary,
  prepareMarysContactRequests,
  prepareMarysDocuments,
  prepareMarysEmptyProfile,
  prepareMarysLogin,
  provider,
  runningPactRequests,
  setupMockServer,
  TestData,
  MARY_ID,
} from "./setup";

test.beforeEach("Clear local storage", async ({ page }) => {
  await clearLocalStorage(page);
});

const DELETE_AFTER = "2027-01-20T10:00:00Z";

async function openDeleteAccount(page: Page) {
  await loginAsMary(page);
  await expect(page.getByAltText("beach-1836467_1920.jpg")).toBeVisible({
    timeout: 10_000,
  });
  // Settings opens the profile page on desktop; wait for its requests.
  await page.getByRole("link", { name: "Settings" }).first().click();
  await page.getByRole("heading", { name: "Delete account" }).click();
  await expect(
    page.getByRole("heading", { name: "Delete account", level: 5 }),
  ).toBeVisible();
}

async function prepareToReachSettings(page: Page) {
  await prepareMarysLogin(page);
  await prepareMarysContactRequests();
  const pact = await prepareMarysDocuments();
  await prepareMarysEmptyProfile();
  return pact;
}

test("mary schedules the deletion of her account", async ({ page }) => {
  // Given
  await prepareToReachSettings(page);
  provider
    .addInteraction()
    .given("mary is signed in with her first device")
    .uponReceiving("a request for a challenge to confirm the deletion")
    .withRequest(
      "POST",
      `/users/${MARY_ID}/devices/${TestData.mary.devices[0].deviceId}/challenges`,
    )
    .willRespondWith(201, (r) =>
      r.headers({ "Content-Type": "application/json" }).jsonBody({
        ephemeralPublicKey: Matchers.like({
          crv: TestData.mary.publicMainKey.crv,
          kty: TestData.mary.publicMainKey.kty,
          x: TestData.mary.publicMainKey.x,
          y: TestData.mary.publicMainKey.y,
        }),
        nonce: Matchers.like("some-random-nonce"),
      }),
    );
  provider
    .addInteraction()
    .given("mary is signed in with her first device")
    .uponReceiving(
      "a request to confirm the deletion with a challenge signature",
    )
    .withRequest(
      "POST",
      `/users/${MARY_ID}/devices/${TestData.mary.devices[0].deviceId}/authentications`,
      (r) =>
        r
          .query({ rebind: "true" })
          .headers({ "Content-Type": "application/json" })
          .jsonBody({ signature: Matchers.string("any-signature") }),
    )
    .willRespondWith(200, (r) =>
      r.headers({
        "Set-Cookie": Matchers.string("Authorization=test-token; Path=/"),
      }),
    );
  await provider
    .addInteraction()
    .given("mary is signed in with her first device")
    .uponReceiving("a request of mary to delete her account")
    .withRequest("POST", `/users/${MARY_ID}/deletion`, (r) =>
      r
        .headers({
          "Content-Type": "application/json",
          Accept: "application/json",
        })
        .jsonBody({ email: Matchers.string("mary@imagey.cloud") }),
    )
    .willRespondWith(202, (r) =>
      r
        .headers({ "Content-Type": "application/json" })
        .jsonBody({ deleteAfter: Matchers.iso8601DateTime(DELETE_AFTER) }),
    )
    .executeTest(async (mockServer) => {
      await setupMockServer(page, mockServer);
      await openDeleteAccount(page);

      // When
      await page.getByLabel("Email").fill("mary@imagey.cloud");
      await page
        .getByLabel("Password", { exact: true })
        .fill(TestData.mary.password);
      await page.getByText("I understand").click();
      await page.getByRole("button", { name: "Delete account" }).click();

      // Then
      await expect(
        page.getByText(/Your account will be deleted on/),
      ).toBeVisible();
      await expect.poll(() => runningPactRequests).toBe(0);
    });
});

test("a wrong password is rejected by the client without a request", async ({
  page,
}) => {
  // Given
  const pact = await prepareToReachSettings(page);
  await pact.executeTest(async (mockServer) => {
    await setupMockServer(page, mockServer);
    await openDeleteAccount(page);

    // When
    await page.getByLabel("Email").fill("mary@imagey.cloud");
    await page.getByLabel("Password", { exact: true }).fill("wrong password");
    await page.getByText("I understand").click();
    await page.getByRole("button", { name: "Delete account" }).click();

    // Then
    await expect(page.getByText("Wrong password")).toBeVisible();
    await expect.poll(() => runningPactRequests).toBe(0);
  });
});

test("mary sees that her account is locked and cancels the deletion", async ({
  page,
}) => {
  // Given: the first request after sign-in is answered with 423 (ADR 0024)
  await prepareMarysLogin(page, true, true);
  provider
    .addInteraction()
    .given("marys account is scheduled for deletion")
    .uponReceiving("a request of mary for her account status")
    .withRequest("GET", `/users/${MARY_ID}/status`, (r) =>
      r.headers({ Accept: "application/json" }),
    )
    .willRespondWith(200, (r) =>
      r.headers({ "Content-Type": "application/json" }).jsonBody({
        state: "DELETION_SCHEDULED",
        deleteAfter: Matchers.iso8601DateTime(DELETE_AFTER),
      }),
    );
  await provider
    .addInteraction()
    .given("marys account is scheduled for deletion")
    .uponReceiving("a request of mary to cancel the deletion of her account")
    .withRequest("DELETE", `/users/${MARY_ID}/deletion`)
    .willRespondWith(204)
    .executeTest(async (mockServer) => {
      await setupMockServer(page, mockServer);
      await loginAsMary(page);
      await expect(
        page.getByText("Your account is being deleted"),
      ).toBeVisible();
      await expect(page.getByText(/will be deleted on/)).toBeVisible();

      // Cancelling reloads the app, which signs in again; that is not part of
      // this contract, so everything after the DELETE is cut off.
      let cancelled = false;
      await page.route("**/users/**", (route) =>
        cancelled ? route.abort() : route.fallback(),
      );
      const response = page.waitForResponse(
        (r) => r.request().method() === "DELETE",
      );

      // When
      await page.getByRole("button", { name: "Cancel deletion" }).click();

      // Then
      expect((await response).status()).toBe(204);
      cancelled = true;
      await expect.poll(() => runningPactRequests).toBe(0);
    });
});

test("mary is told when cancelling the deletion fails", async ({ page }) => {
  // Given
  await prepareMarysLogin(page, true, true);
  await provider
    .addInteraction()
    .given("marys account is scheduled for deletion")
    .uponReceiving("a request of mary for her account status before a failure")
    .withRequest("GET", `/users/${MARY_ID}/status`, (r) =>
      r.headers({ Accept: "application/json" }),
    )
    .willRespondWith(200, (r) =>
      r.headers({ "Content-Type": "application/json" }).jsonBody({
        state: "DELETION_SCHEDULED",
        deleteAfter: Matchers.iso8601DateTime(DELETE_AFTER),
      }),
    )
    .executeTest(async (mockServer) => {
      await setupMockServer(page, mockServer);
      await loginAsMary(page);
      await expect(page.getByText(/will be deleted on/)).toBeVisible();
      await page.route(`**/users/${MARY_ID}/deletion`, (route) =>
        route.fulfill({ status: 500 }),
      );

      // When
      await page.getByRole("button", { name: "Cancel deletion" }).click();

      // Then
      await expect(page.getByText("Something went wrong.")).toBeVisible();
    });
});
