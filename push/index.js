import { initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { onSchedule } from "firebase-functions/v2/scheduler";
import { dispatchTimeReminders } from "./dispatch-time-reminders.js";

initializeApp();

/** Checks due TIME capsules using server time once a minute. */
export const sendDueTimeReminders = onSchedule("every 1 minutes", async () => {
    const result = await dispatchTimeReminders({ db: getFirestore(), messaging: getMessaging() });
    console.info("TIME reminder dispatch", result);
});
