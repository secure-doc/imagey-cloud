// Mirrors Email.isMailbox of the server, which mails to a single plain address
// only: no list, no name, no comment.
const PART = '[^@\\s,;:<>()[\\]"\\\\]+';
const EMAIL_ADDRESS = new RegExp(`^${PART}@${PART}\\.${PART}$`);

export function isEmailAddress(value: string): boolean {
  return EMAIL_ADDRESS.test(value);
}
