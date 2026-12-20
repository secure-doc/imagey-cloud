import { type Page } from "@playwright/test";
import { test, expect } from "./support/fixtures";
import { federatedPair } from "./support/federation";
import {
  expectImageLoaded,
  imagePath,
  inviteNewUser,
  openChat,
  openChats,
  setPassword,
  uploadImage,
} from "./support/users";

// F10 (docs/plans/f10-guest-contributions.md): a member whose account is on another server
// shares images into a group as a copy on the group's server and has a copy of his public profile
// there. Alice and carol have their accounts on A, bob his on B. Everything goes through the UI of
// real clients.

const IMAGE = "beach-4524911_480.jpg";
const BOB_IMAGE = "child-355176_1920.jpg";
const AVATAR = "vitalykobzun-frau-7385461.jpg";

// Changes the display name and the picture of the public profile: Settings > Profile.
async function changeProfile(
  page: Page,
  name: string,
  picture?: string,
): Promise<void> {
  await page.getByRole("link", { name: "Settings" }).click();
  await expect(
    page.getByRole("heading", { name: "Profile", level: 5 }),
  ).toBeVisible();
  await page.locator("button:has(i:text('edit'))").first().click();
  await page.getByLabel("Name").fill(name);
  await page.locator("i:text('check')").first().click();
  if (picture) {
    const chooser = page.waitForEvent("filechooser");
    await page.locator("label", { hasText: "Change Picture" }).click();
    await (await chooser).setFiles(imagePath(picture));
  }
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.getByText("Profile saved")).toBeVisible();
}

// The conversation view is rebuilt while the group and its messages are still loading, which
// drops what was typed; so the message is sent again until it shows.
async function sendWhenSettled(page: Page, text: string): Promise<void> {
  await expect(async () => {
    await page.getByLabel("Type a message").fill(text);
    await page.getByRole("button", { name: "send" }).click();
    await expect(page.getByText(text).first()).toBeVisible({ timeout: 3_000 });
  }).toPass({ timeout: 30_000 });
}

async function shareImage(page: Page, name: string): Promise<void> {
  await page.getByRole("button", { name: "attach_file" }).click();
  await page.locator("dialog").getByAltText(name).click();
}

test("F10: bob shares into alice's group on A, shows with the name and picture of his profile copy, and updates it", async ({
  browser,
}) => {
  test.setTimeout(400_000);
  const { alice, bob } = await federatedPair(browser);
  const carol = await inviteNewUser(browser, alice, "Carol");
  const errors: string[] = [];
  for (const user of [alice, bob, carol]) {
    user.page.on("pageerror", (error) => errors.push(error.message));
  }

  // bob has a name and a picture before he opens the group
  await changeProfile(bob.page, "Bobby from B", AVATAR);

  // alice's group with bob and carol
  await expect(async () => {
    await openChats(alice.page);
    await expect(alice.page.getByText("Carol", { exact: true })).toBeVisible({
      timeout: 3_000,
    });
  }).toPass({ timeout: 30_000 });
  await alice.page
    .getByRole("button", { name: "group_add", exact: true })
    .click();
  await alice.page.getByPlaceholder("Group Name").fill("Team");
  await alice.page.getByRole("checkbox", { name: "Bob", exact: true }).check();
  await alice.page
    .getByRole("checkbox", { name: "Carol", exact: true })
    .check();
  await alice.page.getByRole("button", { name: "Create" }).click();
  await expect(alice.page.getByText("Team", { exact: true })).toBeVisible();
  for (const member of [bob, carol]) {
    await openChats(member.page);
    await openChat(member.page, "Alice");
    await member.page.getByRole("button", { name: "Join" }).click();
    await expect(
      member.page.getByRole("link", { name: "Open", exact: true }),
    ).toBeVisible();
  }

  // 1. bob shares an image of his own server into the group; carol and alice see it
  await uploadImage(bob.page, BOB_IMAGE);
  await openChats(bob.page);
  await openChat(bob.page, "Team");
  await sendWhenSettled(bob.page, "Hello from B");
  await shareImage(bob.page, BOB_IMAGE);
  await expectImageLoaded(bob.page.locator(".shared-document img"));
  for (const member of [carol, alice]) {
    await openChats(member.page);
    await openChat(member.page, "Team");
    await expectImageLoaded(member.page.locator(".shared-document img"));
  }
  // and after a reload bob still sees his copy
  await bob.page.reload();
  await setPassword(bob.page, "unlock");
  await openChats(bob.page);
  await openChat(bob.page, "Team");
  await expectImageLoaded(bob.page.locator(".shared-document img"));

  // 2. carol sees bob with the name and the avatar of his profile copy, not as a bare name; the
  // announcement of the copy is no message of the conversation
  const bobsMessage = carol.page.locator("div.elevate", {
    hasText: "Hello from B",
  });
  await expect(bobsMessage).toContainText("Bobby from B");
  await expect(bobsMessage.locator("img.circle")).toBeVisible();
  await expect(carol.page.getByText("member-profile")).toHaveCount(0);

  // 3. bob changes his name and opens the group again: the next copy is shown to the others
  await changeProfile(bob.page, "Bobby 2", AVATAR);
  await openChats(bob.page);
  await openChat(bob.page, "Team");
  await expect(
    carol.page.locator("div.elevate", { hasText: "Hello from B" }),
  ).toContainText("Bobby 2", { timeout: 30_000 });

  expect(errors).toEqual([]);
});

test("F10: alice shares into bob's group on B as a guest", async ({
  browser,
}) => {
  test.setTimeout(300_000);
  const { alice, bob } = await federatedPair(browser);

  // bob's chat with alice lives on A, the group on B.
  await openChats(bob.page);
  await bob.page
    .getByRole("button", { name: "group_add", exact: true })
    .click();
  await bob.page.getByPlaceholder("Group Name").fill("Projekt");
  await bob.page.getByRole("checkbox", { name: "Alice", exact: true }).check();
  await bob.page.getByRole("button", { name: "Create" }).click();
  await expect(bob.page.getByText("Projekt", { exact: true })).toBeVisible();

  await openChats(alice.page);
  await openChat(alice.page, "Bob");
  await alice.page.getByRole("button", { name: "Join" }).click();
  await alice.page.getByRole("link", { name: "Open", exact: true }).click();

  await uploadImage(alice.page, IMAGE);
  await openChats(alice.page);
  await openChat(alice.page, "Projekt");
  await sendWhenSettled(alice.page, "Hello from A");
  await shareImage(alice.page, IMAGE);
  await expectImageLoaded(alice.page.locator(".shared-document img"));

  await openChats(bob.page);
  await openChat(bob.page, "Projekt");
  await expectImageLoaded(bob.page.locator(".shared-document img"));
});
