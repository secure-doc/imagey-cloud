import { useEffect, useRef, useSyncExternalStore } from "react";
import {
  accountDeletionNotices,
  subscribeToAccountDeletionNotices,
} from "../api/accountDeletionNotice";
import { useAuthentication } from "../contexts/AuthenticationContext";
import { useSettingsKey } from "../contexts/SettingsContext";
import { adoptionService } from "./AdoptionService";

// Acts on what the server says about the owners of the chats and groups of this user: when an
// account is scheduled for deletion, what the user shares with its owner is taken over (ADR 0024).
// Renders nothing.
export default function AccountDeletionWatcher() {
  const { user, settings } = useAuthentication();
  const settingsKey = useSettingsKey();
  const notices = useSyncExternalStore(
    subscribeToAccountDeletionNotices,
    accountDeletionNotices,
  );
  // The owners being handled or done in this session: a notice comes with every read.
  const handled = useRef(new Set<string>());
  useEffect(() => {
    Object.keys(notices)
      .filter((owner) => owner !== user && !handled.current.has(owner))
      .forEach((owner) => {
        handled.current.add(owner);
        adoptionService
          .adoptAllFrom(user, owner, settings.chats, settingsKey)
          .then(() =>
            adoptionService.keepContributions(
              user,
              owner,
              settings.chats,
              settings.documents,
              settingsKey,
            ),
          )
          .catch((e) => {
            // Let the next notice try again.
            handled.current.delete(owner);
            console.warn("Failed to take over what an account leaves", e);
          });
      });
  }, [notices, user, settings.chats, settings.documents, settingsKey]);
  return null;
}
