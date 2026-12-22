// The server marks every read in the tree of an account that is scheduled for deletion with
// "Account-Deletion: <deleteAfter>" (ADR 0024). That is how a client learns, without asking, that a
// chat, a group or a shared folder it uses is about to go: the notices end up here, the watcher in
// App.tsx acts on them.
export const ACCOUNT_DELETION_HEADER = "Account-Deletion";

type Listener = () => void;

let notices: Readonly<Record<string, string>> = {};
const listeners = new Set<Listener>();

export function noticeAccountDeletion(owner: string, deleteAfter: string) {
  if (notices[owner] === deleteAfter) {
    return;
  }
  notices = { ...notices, [owner]: deleteAfter };
  listeners.forEach((listener) => listener());
}

// owner -> when the account is deleted, for the accounts noticed in this session.
export function accountDeletionNotices(): Readonly<Record<string, string>> {
  return notices;
}

export function subscribeToAccountDeletionNotices(listener: Listener) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

// Looks at a response of a path below /users/: whose tree it is from and whether its owner is leaving.
export function inspectResponse(path: string, response: Response) {
  const deleteAfter = response.headers.get(ACCOUNT_DELETION_HEADER);
  const owner = path.split("/")[2];
  if (deleteAfter && owner) {
    noticeAccountDeletion(owner, deleteAfter);
  }
}
