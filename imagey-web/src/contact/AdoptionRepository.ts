import { HttpError } from "../document/DocumentRepository";

// The outcome of asking to take over a chat or a group of an account that is leaving.
export type Adoption =
  | { adopted: true }
  // Somebody else was faster: the document is theirs now.
  | { adopted: false; owner: string };

export const adoptionRepository = {
  // ADR 0024: the server moves the ciphertext of the document from the tree of `from` to ours.
  adopt: async (
    user: string,
    documentId: string,
    from: string,
    accessPath?: string,
  ): Promise<Adoption> => {
    const response = await fetch(
      `/users/${user}/documents/${documentId}/adoption`,
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json",
          ...(accessPath ? { "Access-Path": accessPath } : {}),
        },
        body: JSON.stringify({ from }),
        credentials: "same-origin",
      },
    );
    if (response.status === 409) {
      const { owner } = await response.json();
      return { adopted: false, owner };
    }
    if (!response.ok) {
      throw new HttpError(response.status);
    }
    return { adopted: true };
  },
};
