package com.termux.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

import com.termux.R;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.termux.plugins.TermuxPluginUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.REMOTE_CONTROL_SERVICE;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * A service that receives {@link REMOTE_CONTROL_SERVICE#ACTION_REMOTE_CONTROL} intents from third
 * party apps and plugins, allowing them to manage terminal sessions remotely.
 *
 * Supported commands (via {@link REMOTE_CONTROL_SERVICE#EXTRA_COMMAND}):
 * <ul>
 *   <li>{@code list_sessions} - List all terminal sessions with their index, handle, name, and running state</li>
 *   <li>{@code get_session_info} - Get detailed info about a session (by index or handle)</li>
 *   <li>{@code create_session} - Create a new terminal session (optionally with a name)</li>
 *   <li>{@code close_session} - Close a terminal session (by index or handle)</li>
 *   <li>{@code send_input} - Send text input to a terminal session (by index or handle)</li>
 *   <li>{@code set_session} - Switch the active session (by index or handle)</li>
 * </ul>
 *
 * Requires {@code com.termux.permission.RUN_COMMAND} permission and the {@code allow-external-apps}
 * property to be set to {@code true} in {@code ~/.termux/termux.properties}.
 *
 * Results are returned via a {@link PendingIntent} passed as
 * {@link REMOTE_CONTROL_SERVICE#EXTRA_PENDING_INTENT}.
 */
public class RemoteControlService extends Service {

    private static final String LOG_TAG = "RemoteControlService";

    class LocalBinder extends Binder {
        public final RemoteControlService service = RemoteControlService.this;
    }

    private final IBinder mBinder = new RemoteControlService.LocalBinder();

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    @Override
    public void onCreate() {
        Logger.logVerbose(LOG_TAG, "onCreate");
        runStartForeground();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.logDebug(LOG_TAG, "onStartCommand");

        if (intent == null) return Service.START_NOT_STICKY;

        // Run again in case service is already started and onCreate() is not called
        runStartForeground();

        Logger.logVerboseExtended(LOG_TAG, "Intent Received:\n" + IntentUtils.getIntentString(intent));

        // If invalid action passed, then just return
        if (!REMOTE_CONTROL_SERVICE.ACTION_REMOTE_CONTROL.equals(intent.getAction())) {
            sendErrorResult(intent, 1, getString(R.string.error_remote_control_service_invalid_intent_action, intent.getAction()));
            return stopService();
        }

        // If "allow-external-apps" property is not set to "true", then just return
        String errmsg = TermuxPluginUtils.checkIfAllowExternalAppsPolicyIsViolated(this, LOG_TAG);
        if (errmsg != null) {
            sendErrorResult(intent, 2, errmsg);
            return stopService();
        }

        String command = IntentUtils.getStringExtraIfSet(intent, REMOTE_CONTROL_SERVICE.EXTRA_COMMAND, null);
        if (command == null || command.isEmpty()) {
            sendErrorResult(intent, 3, getString(R.string.error_remote_control_service_mandatory_extra_missing, REMOTE_CONTROL_SERVICE.EXTRA_COMMAND));
            return stopService();
        }

        switch (command) {
            case REMOTE_CONTROL_SERVICE.COMMAND_LIST_SESSIONS:
                handleListSessions(intent);
                break;
            case REMOTE_CONTROL_SERVICE.COMMAND_GET_SESSION_INFO:
                handleGetSessionInfo(intent);
                break;
            case REMOTE_CONTROL_SERVICE.COMMAND_CREATE_SESSION:
                handleCreateSession(intent);
                break;
            case REMOTE_CONTROL_SERVICE.COMMAND_CLOSE_SESSION:
                handleCloseSession(intent);
                break;
            case REMOTE_CONTROL_SERVICE.COMMAND_SEND_INPUT:
                handleSendInput(intent);
                break;
            case REMOTE_CONTROL_SERVICE.COMMAND_SET_SESSION:
                handleSetSession(intent);
                break;
            default:
                sendErrorResult(intent, 4, getString(R.string.error_remote_control_service_invalid_command, command));
                break;
        }

        return stopService();
    }

    private void handleListSessions(Intent intent) {
        TermuxService service = getTermuxService();
        if (service == null) {
            sendErrorResult(intent, 10, getString(R.string.error_remote_control_service_termux_service_not_running));
            return;
        }

        try {
            JSONArray sessionsArray = new JSONArray();
            List<TermuxSession> sessions = service.getTermuxSessions();
            for (int i = 0; i < sessions.size(); i++) {
                TermuxSession termuxSession = sessions.get(i);
                TerminalSession terminalSession = termuxSession.getTerminalSession();
                JSONObject sessionObj = new JSONObject();
                sessionObj.put("index", i);
                sessionObj.put("handle", terminalSession.mHandle);
                sessionObj.put("name", terminalSession.mSessionName != null ? terminalSession.mSessionName : "");
                sessionObj.put("running", terminalSession.isRunning());
                sessionObj.put("pid", terminalSession.getPid());
                sessionsArray.put(sessionObj);
            }

            JSONObject result = new JSONObject();
            result.put("sessions", sessionsArray);
            result.put("count", sessions.size());
            sendSuccessResult(intent, result.toString());
        } catch (JSONException e) {
            Logger.logError(LOG_TAG, "Failed to build sessions list JSON: " + e.getMessage());
            sendErrorResult(intent, 11, "Failed to build sessions list");
        }
    }

    private void handleGetSessionInfo(Intent intent) {
        TermuxService service = getTermuxService();
        if (service == null) {
            sendErrorResult(intent, 10, getString(R.string.error_remote_control_service_termux_service_not_running));
            return;
        }

        TerminalSession terminalSession = resolveSession(intent, service);
        if (terminalSession == null) return;

        try {
            TerminalEmulator emulator = terminalSession.getEmulator();
            JSONObject result = new JSONObject();
            result.put("handle", terminalSession.mHandle);
            result.put("name", terminalSession.mSessionName != null ? terminalSession.mSessionName : "");
            result.put("running", terminalSession.isRunning());
            result.put("pid", terminalSession.getPid());

            if (emulator != null) {
                result.put("columns", emulator.mColumns);
                result.put("rows", emulator.mRows);
                // Get the visible screen text (current screen content)
                String screenText = emulator.getScreen().getTranscriptText();
                // Limit screen text to avoid overly large intents
                if (screenText.length() > 64000) {
                    screenText = screenText.substring(screenText.length() - 64000);
                }
                result.put("transcript", screenText);
            }
            sendSuccessResult(intent, result.toString());
        } catch (JSONException e) {
            Logger.logError(LOG_TAG, "Failed to build session info JSON: " + e.getMessage());
            sendErrorResult(intent, 11, "Failed to build session info");
        }
    }

    private void handleCreateSession(Intent intent) {
        TermuxService service = getTermuxService();
        if (service == null) {
            sendErrorResult(intent, 10, getString(R.string.error_remote_control_service_termux_service_not_running));
            return;
        }

        String sessionName = IntentUtils.getStringExtraIfSet(intent, REMOTE_CONTROL_SERVICE.EXTRA_SESSION_NAME, null);
        TermuxSession newSession = service.createTermuxSession(null, null, null, null, false, sessionName);
        if (newSession == null) {
            sendErrorResult(intent, 12, "Failed to create new terminal session");
            return;
        }

        try {
            TerminalSession terminalSession = newSession.getTerminalSession();
            JSONObject result = new JSONObject();
            result.put("handle", terminalSession.mHandle);
            result.put("name", terminalSession.mSessionName != null ? terminalSession.mSessionName : "");
            result.put("index", service.getIndexOfSession(terminalSession));
            sendSuccessResult(intent, result.toString());
        } catch (JSONException e) {
            Logger.logError(LOG_TAG, "Failed to build create session result JSON: " + e.getMessage());
            sendErrorResult(intent, 11, "Failed to build session result");
        }
    }

    private void handleCloseSession(Intent intent) {
        TermuxService service = getTermuxService();
        if (service == null) {
            sendErrorResult(intent, 10, getString(R.string.error_remote_control_service_termux_service_not_running));
            return;
        }

        TerminalSession terminalSession = resolveSession(intent, service);
        if (terminalSession == null) return;

        service.removeTermuxSession(terminalSession);

        try {
            JSONObject result = new JSONObject();
            result.put("handle", terminalSession.mHandle);
            result.put("closed", true);
            sendSuccessResult(intent, result.toString());
        } catch (JSONException e) {
            Logger.logError(LOG_TAG, "Failed to build close session result JSON: " + e.getMessage());
            sendErrorResult(intent, 11, "Failed to build session result");
        }
    }

    private void handleSendInput(Intent intent) {
        TermuxService service = getTermuxService();
        if (service == null) {
            sendErrorResult(intent, 10, getString(R.string.error_remote_control_service_termux_service_not_running));
            return;
        }

        TerminalSession terminalSession = resolveSession(intent, service);
        if (terminalSession == null) return;

        String input = IntentUtils.getStringExtraIfSet(intent, REMOTE_CONTROL_SERVICE.EXTRA_INPUT, null);
        if (input == null) {
            sendErrorResult(intent, 3, getString(R.string.error_remote_control_service_mandatory_extra_missing, REMOTE_CONTROL_SERVICE.EXTRA_INPUT));
            return;
        }

        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        terminalSession.write(bytes, 0, bytes.length);

        try {
            JSONObject result = new JSONObject();
            result.put("handle", terminalSession.mHandle);
            result.put("bytes_written", bytes.length);
            sendSuccessResult(intent, result.toString());
        } catch (JSONException e) {
            Logger.logError(LOG_TAG, "Failed to build send input result JSON: " + e.getMessage());
            sendErrorResult(intent, 11, "Failed to build send input result");
        }
    }

    private void handleSetSession(Intent intent) {
        TermuxService service = getTermuxService();
        if (service == null) {
            sendErrorResult(intent, 10, getString(R.string.error_remote_control_service_termux_service_not_running));
            return;
        }

        TerminalSession terminalSession = resolveSession(intent, service);
        if (terminalSession == null) return;

        // Bring TermuxActivity to front and request it to switch sessions
        Intent activityIntent = new Intent(this, TermuxActivity.class);
        activityIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        activityIntent.putExtra("session_handle", terminalSession.mHandle);
        startActivity(activityIntent);

        try {
            JSONObject result = new JSONObject();
            result.put("handle", terminalSession.mHandle);
            result.put("switched", true);
            sendSuccessResult(intent, result.toString());
        } catch (JSONException e) {
            Logger.logError(LOG_TAG, "Failed to build set session result JSON: " + e.getMessage());
            sendErrorResult(intent, 11, "Failed to build session result");
        }
    }

    /**
     * Resolve a terminal session from the intent extras. Sessions can be identified either by
     * index ({@link REMOTE_CONTROL_SERVICE#EXTRA_SESSION_INDEX}) or by handle
     * ({@link REMOTE_CONTROL_SERVICE#EXTRA_SESSION_HANDLE}).
     */
    private TerminalSession resolveSession(Intent intent, TermuxService service) {
        String sessionHandle = IntentUtils.getStringExtraIfSet(intent, REMOTE_CONTROL_SERVICE.EXTRA_SESSION_HANDLE, null);
        Integer sessionIndex = IntentUtils.getIntegerExtraIfSet(intent, REMOTE_CONTROL_SERVICE.EXTRA_SESSION_INDEX, null);

        TerminalSession terminalSession = null;

        if (sessionHandle != null) {
            terminalSession = service.getTerminalSessionForHandle(sessionHandle);
            if (terminalSession == null) {
                sendErrorResult(intent, 20, getString(R.string.error_remote_control_service_session_not_found_by_handle, sessionHandle));
                return null;
            }
        } else if (sessionIndex != null) {
            TermuxSession termuxSession = service.getTermuxSession(sessionIndex);
            if (termuxSession == null) {
                sendErrorResult(intent, 21, getString(R.string.error_remote_control_service_session_not_found_by_index, sessionIndex));
                return null;
            }
            terminalSession = termuxSession.getTerminalSession();
        } else {
            sendErrorResult(intent, 22, getString(R.string.error_remote_control_service_no_session_identifier));
            return null;
        }

        return terminalSession;
    }

    /**
     * Get the running TermuxService instance, or null if not running.
     * This is safe because both services run in the same process.
     */
    private TermuxService getTermuxService() {
        return TermuxService.getRunningInstance();
    }

    private void sendSuccessResult(Intent intent, String resultData) {
        PendingIntent pendingIntent = intent.getParcelableExtra(REMOTE_CONTROL_SERVICE.EXTRA_PENDING_INTENT);
        if (pendingIntent == null) return;

        try {
            Intent resultIntent = new Intent();
            resultIntent.putExtra(REMOTE_CONTROL_SERVICE.EXTRA_RESULT_CODE, 0);
            resultIntent.putExtra(REMOTE_CONTROL_SERVICE.EXTRA_RESULT, resultData);
            pendingIntent.send(this, 0, resultIntent);
        } catch (PendingIntent.CanceledException e) {
            Logger.logError(LOG_TAG, "Result PendingIntent was cancelled: " + e.getMessage());
        }
    }

    private void sendErrorResult(Intent intent, int errorCode, String errorMessage) {
        Logger.logError(LOG_TAG, "Error " + errorCode + ": " + errorMessage);

        PendingIntent pendingIntent = intent.getParcelableExtra(REMOTE_CONTROL_SERVICE.EXTRA_PENDING_INTENT);
        if (pendingIntent == null) return;

        try {
            Intent resultIntent = new Intent();
            resultIntent.putExtra(REMOTE_CONTROL_SERVICE.EXTRA_RESULT_CODE, errorCode);
            resultIntent.putExtra(REMOTE_CONTROL_SERVICE.EXTRA_RESULT, errorMessage);
            pendingIntent.send(this, errorCode, resultIntent);
        } catch (PendingIntent.CanceledException e) {
            Logger.logError(LOG_TAG, "Result PendingIntent was cancelled: " + e.getMessage());
        }
    }

    private int stopService() {
        runStopForeground();
        return Service.START_NOT_STICKY;
    }

    private void runStartForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setupNotificationChannel();
            startForeground(TermuxConstants.TERMUX_REMOTE_CONTROL_NOTIFICATION_ID, buildNotification());
        }
    }

    private void runStopForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            stopForeground(true);
        }
    }

    private Notification buildNotification() {
        Notification.Builder builder = NotificationUtils.geNotificationBuilder(this,
            TermuxConstants.TERMUX_REMOTE_CONTROL_NOTIFICATION_CHANNEL_ID, Notification.PRIORITY_LOW,
            TermuxConstants.TERMUX_REMOTE_CONTROL_NOTIFICATION_CHANNEL_NAME, null, null,
            null, null, NotificationUtils.NOTIFICATION_MODE_SILENT);
        if (builder == null) return null;

        builder.setShowWhen(false);
        builder.setSmallIcon(R.drawable.ic_service_notification);
        builder.setColor(0xFF607D8B);

        return builder.build();
    }

    private void setupNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;

        NotificationUtils.setupNotificationChannel(this, TermuxConstants.TERMUX_REMOTE_CONTROL_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_REMOTE_CONTROL_NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
    }

}
