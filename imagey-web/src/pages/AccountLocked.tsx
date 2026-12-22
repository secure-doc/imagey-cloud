import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { authenticationRepository } from "../authentication/AuthenticationRepository";
import { UserId } from "../authentication/UserId";

// Shown instead of the app while the account is scheduled for deletion
// (ADR 0024): the server answers every other request with 423.
export default function AccountLocked({
  user,
  onCancelled,
}: {
  user: UserId;
  onCancelled: () => void;
}) {
  const { t, i18n } = useTranslation();
  const [deleteAfter, setDeleteAfter] = useState<string>();
  const [error, setError] = useState(false);

  useEffect(() => {
    authenticationRepository
      .loadAccountStatus(user)
      .then((status) => setDeleteAfter(status.deleteAfter))
      .catch(() => setError(true));
  }, [user]);

  const cancel = async () => {
    setError(false);
    try {
      await authenticationRepository.cancelAccountDeletion(user);
      onCancelled();
    } catch (e) {
      console.warn("Failed to cancel the deletion of the account", e);
      setError(true);
    }
  };

  return (
    <dialog className="surface-bright" open>
      <h5 className="primary-text">{t("Your account is being deleted")}</h5>
      {deleteAfter && (
        <p>
          {t("Your account will be deleted on {{date}}.", {
            date: new Date(deleteAfter).toLocaleDateString(i18n.language),
          })}
        </p>
      )}
      {error && <p className="error-text">{t("Something went wrong.")}</p>}
      <nav className="right-align">
        <button
          className="transparent"
          onClick={() => window.location.reload()}
        >
          {t("Sign out")}
        </button>
        <button onClick={cancel}>{t("Cancel deletion")}</button>
      </nav>
    </dialog>
  );
}
