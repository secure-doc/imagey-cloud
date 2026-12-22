import { useState } from "react";
import { useTranslation } from "react-i18next";
import { SettingsList } from "./Settings";
import { useBackButton } from "../contexts/ActionBarContext";
import { useAuthentication } from "../contexts/AuthenticationContext";
import { authenticationService } from "../authentication/AuthenticationService";

// "Delete account" under Settings (ADR 0024). The server cannot check the
// password; the client does, by unlocking the device key with it before it
// answers the fresh challenge the server demands.
export default function DeleteAccount() {
  const { t, i18n } = useTranslation();
  useBackButton();
  const authentication = useAuthentication();
  const [email, setEmail] = useState(authentication.email ?? "");
  const [password, setPassword] = useState("");
  const [understood, setUnderstood] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<"password" | "failed">();
  const [deleteAfter, setDeleteAfter] = useState<string>();

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(undefined);
    try {
      const result = await authenticationService.deleteAccount(
        authentication.user,
        email,
        password,
      );
      // The sessions are gone; signing in again leads to the screen of the
      // locked account, where the deletion can be cancelled.
      setDeleteAfter(result.deleteAfter);
    } catch (e) {
      console.warn("Failed to schedule the deletion of the account", e);
      // A wrong password fails while unlocking the device key, before any
      // request is made.
      setError(
        e instanceof DOMException || e instanceof Error ? "password" : "failed",
      );
      setBusy(false);
    }
  };

  return (
    <main className="grid no-margin">
      <SettingsList className="m l" />
      <section className="col scroll s12 m6 l6 padding">
        <h5>{t("Delete account")}</h5>
        {deleteAfter ? (
          <>
            <p>
              {t("Your account will be deleted on {{date}}.", {
                date: new Date(deleteAfter).toLocaleDateString(i18n.language),
              })}
            </p>
            <nav>
              <button onClick={() => window.location.assign("/")}>
                {t("Sign out")}
              </button>
            </nav>
          </>
        ) : (
          <>
            <ul>
              <li>
                {t(
                  "Your account is locked at once and deleted after 30 days. Until then you can cancel the deletion by signing in.",
                )}
              </li>
              <li>
                {t(
                  "Chats and groups you started go to the people you chat with. Your messages stay with them.",
                )}
              </li>
              <li>
                {t(
                  "Documents and folders you shared disappear after 30 days. Others can copy them until then.",
                )}
              </li>
            </ul>
            <form onSubmit={handleSubmit}>
              <div className="field label border">
                <input
                  id="delete-email"
                  type="email"
                  value={email}
                  onChange={(e) => setEmail(e.target.value)}
                />
                <label htmlFor="delete-email">{t("Email")}</label>
                <span className="helper">
                  {t("We send you a mail about the deletion.")}
                </span>
              </div>
              <div
                className={`field label border ${error === "password" ? "invalid" : ""}`}
              >
                <input
                  id="delete-password"
                  type="password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                />
                <label htmlFor="delete-password">{t("Password")}</label>
                <span className="error">
                  {error === "password" ? t("Wrong password") : ""}
                </span>
              </div>
              <label className="checkbox">
                <input
                  type="checkbox"
                  checked={understood}
                  onChange={(e) => setUnderstood(e.target.checked)}
                />
                <span>{t("I understand")}</span>
              </label>
              {error === "failed" && (
                <div className="error small-text">
                  {t("Failed to delete the account")}
                </div>
              )}
              <nav>
                <button
                  type="submit"
                  className="error"
                  disabled={busy || !understood || !password || !email}
                >
                  {t("Delete account")}
                </button>
              </nav>
            </form>
          </>
        )}
      </section>
    </main>
  );
}
