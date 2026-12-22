import type { Page } from "@playwright/test";
import { test, expect } from "./support/fixtures";
import { mailCount, waitForMailLink } from "./support/mailbox";
import {
  baseURL,
  connectedPair,
  enterPassword,
  DELETION_PURGE_MS,
  deleteAccount,
  createFolder,
  expectImageLoaded,
  inviteNewUser,
  login,
  openChat,
  openChats,
  registerUser,
  sendMessage,
  uploadFileHere,
  uploadImage,
  uploadImageHere,
} from "./support/users";

test.describe.configure({ timeout: 240_000 });

// E8: account deletion with grace period and adoption (ADR 0024). Server A of the stack deletes
// 45 s after the request and sweeps every 2 s.

test("E8: bob takes over the chat of alice, who deletes her account, and keeps writing", async ({
  browser,
}) => {
  const { alice, bob } = await connectedPair(browser);
  await openChat(alice.page, bob.name);
  await sendMessage(alice.page, "Before the deletion");
  await deleteAccount(alice.page, alice.email);

  // bob sees the notice and adopts the chat without doing anything
  await openChats(bob.page);
  await expect(
    bob.page.getByText(/Alice deletes the account on/),
  ).toBeVisible();
  await openChat(bob.page, alice.name);
  await expect(bob.page.getByText("Before the deletion")).toBeVisible();
  await sendMessage(bob.page, "Bob goes on");
  // give the takeover time to be written down
  await bob.page.waitForTimeout(3_000);

  // after the purge everything is still there - it is bob's chat now
  await bob.page.waitForTimeout(DELETION_PURGE_MS);
  await login(bob.page, bob.email);
  await openChats(bob.page);
  await openChat(bob.page, alice.name);
  await expect(bob.page.getByText("Before the deletion")).toBeVisible();
  await expect(bob.page.getByText("Bob goes on")).toBeVisible();
  await sendMessage(bob.page, "Still here");
});

test("E8: alice cancels the deletion during the grace period", async ({
  browser,
}) => {
  const { alice, bob } = await connectedPair(browser);
  await openChat(alice.page, bob.name);
  await sendMessage(alice.page, "Hello Bob");
  await deleteAccount(alice.page, alice.email);

  // signing in again leads to the locked screen, which cancels
  await loginToLockedScreen(alice.page, alice.email);
  await expect(
    alice.page.getByText(/Your account will be deleted on/),
  ).toBeVisible();
  await alice.page.getByRole("button", { name: "Cancel deletion" }).click();
  await expect(alice.page.getByRole("link", { name: "Images" })).toBeVisible();

  // everything is as before: alice writes again and bob reads both messages
  await openChats(alice.page);
  await openChat(alice.page, bob.name);
  await sendMessage(alice.page, "Back again");
  await openChats(bob.page);
  await openChat(bob.page, alice.name);
  await expect(bob.page.getByText("Hello Bob")).toBeVisible();
  await expect(bob.page.getByText("Back again")).toBeVisible();
});

test("E8: bob and carol keep the group of alice, and bob keeps his contribution and a copy of her folder", async ({
  browser,
}) => {
  const first = "beach-4524911_480.jpg";
  const contribution = "beach-1836467_1920.jpg";
  const alice = await registerUser(browser, "alice");
  const bob = await inviteNewUser(browser, alice, "Bob", "Alice");
  const carol = await inviteNewUser(browser, alice, "Carol");

  await createGroup(alice.page, "Team", ["Bob", "Carol"]);
  for (const member of [bob, carol]) {
    await openChats(member.page);
    await openChat(member.page, "Alice");
    await member.page.getByRole("button", { name: "Join" }).click();
    await expect(
      member.page.getByRole("link", { name: "Open", exact: true }),
    ).toBeVisible();
  }
  await openChats(alice.page);
  await openChat(alice.page, "Team");
  await sendMessage(alice.page, "Hello team");

  // alice shares a folder with bob, who adds an image
  await alice.page.getByRole("link", { name: "Home" }).click();
  await alice.page.getByRole("link", { name: "Images" }).click();
  await createFolder(alice.page, "Urlaub");
  await alice.page
    .getByAltText("Urlaub", { exact: true })
    .click({ force: true });
  await uploadImageHere(alice.page, first);
  // a sub-folder with a file that is no image, to be copied as well
  await createFolder(alice.page, "Tag 1");
  await alice.page.getByAltText("Tag 1").click({ force: true });
  await uploadFileHere(alice.page, "shared.txt");
  await alice.page.getByRole("button", { name: "back-button" }).click();
  await expect(alice.page.getByAltText(first)).toBeVisible();
  await expect(alice.page.getByAltText("Tag 1")).toBeVisible();
  await expect(alice.page.locator("text='Upload Document'")).toBeAttached();
  await alice.page.locator("*[aria-label='add-menu']").click();
  await alice.page.getByText("Share folder", { exact: true }).click();
  await alice.page.getByLabel("Contact").selectOption({ label: "Bob" });
  await alice.page.getByLabel("May add content").check({ force: true });
  await alice.page.getByRole("button", { name: "Share", exact: true }).click();
  await expect(alice.page.getByRole("dialog")).toHaveCount(0);

  await openChats(bob.page);
  await openChat(bob.page, "Alice");
  await bob.page.getByRole("button", { name: "Open" }).click();
  await uploadImageHere(bob.page, contribution);

  await deleteAccount(alice.page, alice.email);

  // bob and carol open their chats; one of them adopts the group, the other is told who did
  for (const member of [bob, carol]) {
    await openChats(member.page);
    await expect(
      member.page.getByText(/Alice deletes the account on/),
    ).toBeVisible();
    await openChat(member.page, "Team");
    await expect(member.page.getByText("Hello team")).toBeVisible();
  }
  // bob copies the shared folder; his contribution is hung into "From Urlaub" on its own
  await bob.page.getByRole("link", { name: "Home" }).click();
  await bob.page.getByRole("link", { name: "Images" }).click();
  await bob.page.getByRole("button", { name: "shared-with-me" }).click();
  await bob.page.getByRole("button", { name: "Copy to my files" }).click();
  await expect(bob.page.getByRole("button", { name: "Copied" })).toBeVisible({
    timeout: 30_000,
  });
  await bob.page.waitForTimeout(5_000);

  await bob.page.waitForTimeout(DELETION_PURGE_MS);

  // after the purge: the group lives on for both
  for (const member of [bob, carol]) {
    await login(member.page, member.email);
    await openChats(member.page);
    await openChat(member.page, "Team");
    await expect(member.page.getByText("Hello team")).toBeVisible();
    await sendMessage(member.page, `${member.name} here`);
  }
  // and bob has both folders in his own files
  await bob.page.getByRole("link", { name: "Home" }).click();
  await bob.page.getByRole("link", { name: "Images" }).click();
  await bob.page.getByAltText("Urlaub", { exact: true }).click({ force: true });
  await expectImageLoaded(bob.page.getByAltText(first));
  await bob.page.getByAltText("Tag 1").click({ force: true });
  await expect(bob.page.getByLabel("shared.txt")).toBeVisible();
  await bob.page.getByRole("button", { name: "back-button" }).click();
  await bob.page.getByRole("button", { name: "back-button" }).click();
  await bob.page.getByAltText("From Urlaub").click({ force: true });
  await expectImageLoaded(bob.page.getByAltText(contribution));
});

test("E8: bob keeps an image alice shared in the chat", async ({ browser }) => {
  const image = "beach-4524911_480.jpg";
  const { alice, bob } = await connectedPair(browser);
  await uploadImage(alice.page, image);
  await alice.page.getByRole("link", { name: "Chats" }).first().click();
  await openChat(alice.page, bob.name);
  await alice.page.getByRole("button", { name: "attach_file" }).click();
  await alice.page.locator("dialog").getByAltText(image).click();
  await expect(alice.page.locator(".shared-document img")).toBeVisible();
  await deleteAccount(alice.page, alice.email);

  // bob copies the image into his own files while the account of alice is still there
  await openChats(bob.page);
  await openChat(bob.page, alice.name);
  await expectImageLoaded(bob.page.locator(".shared-document img"));
  await bob.page.getByRole("button", { name: "Copy to my files" }).click();
  await expect(bob.page.getByRole("button", { name: "Copied" })).toBeVisible({
    timeout: 30_000,
  });
  await bob.page.waitForTimeout(DELETION_PURGE_MS);

  await login(bob.page, bob.email);
  await bob.page.getByRole("link", { name: "Images" }).click();
  await expectImageLoaded(bob.page.getByAltText(image));
});

test("E8: the email of a purged account can register again", async ({
  browser,
}) => {
  const alice = await registerUser(browser, "alice");
  await deleteAccount(alice.page, alice.email);
  await alice.page.waitForTimeout(DELETION_PURGE_MS);

  // the old account is gone: the same address registers a new, empty one
  const again = await registerUser(browser, "alice", "a", alice.email);
  await expect(again.page.getByRole("link", { name: "Images" })).toBeVisible();
  await again.page.getByRole("link", { name: "Images" }).click();
  await expect(again.page.locator("img[alt]")).toHaveCount(0);
});

async function createGroup(
  page: Page,
  name: string,
  members: string[],
): Promise<void> {
  await page.getByRole("button", { name: "group_add", exact: true }).click();
  await page.getByPlaceholder("Group Name").fill(name);
  for (const member of members) {
    await page.getByRole("checkbox", { name: member, exact: true }).check();
  }
  await page.getByRole("button", { name: "Create" }).click();
  await expect(page.getByText(name, { exact: true })).toBeVisible();
}

// A locked account does not get into the app: the unlock leads to the screen that cancels.
async function loginToLockedScreen(page: Page, email: string): Promise<void> {
  const mails = await mailCount(email);
  await page.goto("/");
  await page.getByPlaceholder("email@imagey.cloud").fill(email);
  await page.getByRole("button", { name: "Confirm", exact: true }).click();
  const link = await waitForMailLink(email, /^\/authentications\//, baseURL(), {
    after: mails,
  });
  await page.goto(link);
  await enterPassword(page, "unlock");
}
