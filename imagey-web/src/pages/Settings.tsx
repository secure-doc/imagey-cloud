import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router";

export default function Settings() {
  return (
    <main>
      <SettingsList />
    </main>
  );
}

export function SettingsList({ className }: { className?: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  return (
    <section
      className={
        className ? className + " col scroll s12 m6 l6" : "col scroll s12 m6 l6"
      }
    >
      <ul className="list border">
        <li className="ripple" onClick={() => navigate("/settings/profile")}>
          <i>person</i>
          <div className="max">
            <h6 className="small">{t("Profile")}</h6>
          </div>
        </li>
        <li className="ripple" onClick={() => navigate("/settings/devices")}>
          <i>devices</i>
          <div className="max">
            <h6 className="small">{t("Devices")}</h6>
          </div>
        </li>
        <li
          className="ripple"
          onClick={() => navigate("/settings/notifications")}
        >
          <i>notifications</i>
          <div className="max">
            <h6 className="small">{t("Notifications")}</h6>
          </div>
        </li>
        <li
          className="ripple"
          onClick={() => navigate("/settings/delete-account")}
        >
          <i>delete_forever</i>
          <div className="max">
            <h6 className="small">{t("Delete account")}</h6>
          </div>
        </li>
      </ul>
    </section>
  );
}
