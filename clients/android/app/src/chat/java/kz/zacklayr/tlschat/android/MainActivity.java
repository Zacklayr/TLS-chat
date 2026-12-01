package kz.zacklayr.tlschat.android;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.enums.ReadyState;
import org.java_websocket.handshake.ServerHandshake;

import android.app.Activity;
import android.app.AlertDialog;
import android.Manifest;
import android.content.pm.PackageManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.ScrollView;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal native Android client using the shared TLS-Chat REST API. */
public final class MainActivity extends Activity {
    private static final int FILE_REQUEST = 42;
    private static final int WEBRTC_PERMISSION_REQUEST = 43;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<ChatItem> chatItems = new ArrayList<>();
    private volatile boolean destroyed;
    private volatile int sessionGeneration;
    private String attachmentChatId;
    private int attachmentGeneration;
    private String token;
    private String webUserJson;
    private String server;
    private TextView status;
    private EditText serverInput;
    private EditText usernameInput;
    private EditText passwordInput;
    private EditText composer;
    private ListView chatList;
    private TextView messages;
    private WebView messageView;
    private ChatItem selectedChat;
    private String activeCallId;
    private String incomingCallId;
    private String pendingCallChatId;
    private String pendingCallMediaType;
    private WebSocketClient realtimeSocket;
    private boolean realtimeConnecting;
    private WebView webRtcView;
    private boolean notificationPollStarted;
    private final Set<String> shownNotifications = new HashSet<>();

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        showLogin();
    }

    private void showLogin() {
        LinearLayout form = column();
        serverInput = input("https://your-tls-chat-host", false);
        serverInput.setText(getPreferences(0).getString("chat_server", "https://avengers-chat-8022390115f6.herokuapp.com"));
        heading(form, "TLS Chat", "Закрытая связь вашей команды");
        usernameInput = input("Логин", false);
        passwordInput = input("Пароль", true);
        Button login = new Button(this);
        login.setText("Войти");
        Button register = new Button(this);
        register.setText("Подать заявку");
        status = new TextView(this);
        form.addView(serverInput);
        form.addView(usernameInput);
        form.addView(passwordInput);
        form.addView(login);
        form.addView(register);

        form.addView(status);
        login.setOnClickListener(view -> login());
        register.setOnClickListener(view -> showRegistration());

        showForm(form);
    }

    private void showRegistration() {
        LinearLayout form = column();
        heading(form, "Регистрация", "Заполните данные для одобрения вашей заявки");
        EditText fullName = input("Full name", false);
        android.widget.Spinner workplace = new android.widget.Spinner(this);
        android.widget.Spinner profession = new android.widget.Spinner(this);
        String[] workplaces = {"Выберите направление", "Высшее руководство", "Разработка движка",
                "Разработка интеграций и портирования", "Геймдизайн", "Арт и анимация",
                "Нарратив и сценарий", "Звук", "Локализация и адаптация", "Техподдержка",
                "Кибербезопасность", "Оборудование и закупки", "HR", "QA", "Управление проектами"};
        ArrayAdapter<String> workplaceAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, workplaces);
        workplace.setAdapter(workplaceAdapter);
        updateProfessionChoices(profession, workplaces[0]);
        workplace.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                updateProfessionChoices(profession, workplaces[position]);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { updateProfessionChoices(profession, workplaces[0]); }
        });
        EditText region = input("Region", false);
        EditText phone = input("Phone", false);
        Button submit = new Button(this);
        submit.setText("Send registration");
        Button back = new Button(this);
        back.setText("Back to login");
        TextView result = new TextView(this);
        status = result;
        phone.setInputType(InputType.TYPE_CLASS_PHONE);
        form.addView(fullName);
        form.addView(profession);
        form.addView(workplace);
        form.addView(region);
        form.addView(phone);
        form.addView(submit);
        form.addView(back);
        form.addView(result);
        submit.setOnClickListener(view -> {
            String registrationServer = serverInput == null ? "" : serverInput.getText().toString().trim().replaceAll("/+$", "");
            if (!validServer(registrationServer)) {
                result.setText("Enter an HTTPS server URL on the login screen first");
                return;
            }
            server = registrationServer;
            String body = "{\"fullName\":\"" + escape(fullName.getText().toString())
                    + "\",\"profession\":\"" + escape(String.valueOf(profession.getSelectedItem()))
                    + "\",\"workplace\":\"" + escape(String.valueOf(workplace.getSelectedItem()))
                    + "\",\"region\":\"" + escape(region.getText().toString())
                    + "\",\"phone\":\"" + escape(phone.getText().toString()) + "\"}";
            request("POST", "/api/registration", body,
                    response -> result.setText("Registration submitted. The registrar will review it."));
        });
        back.setOnClickListener(view -> showLogin());
        showForm(form);
    }

    private void login() {
        server = serverInput.getText().toString().trim().replaceAll("/+$", "");
        if (!validServer(server)) {
            setStatus("Use an HTTPS server URL");
            return;
        }
        String username = usernameInput.getText().toString().trim();
        String password = passwordInput.getText().toString();
        if (username.trim().isEmpty() || password.trim().isEmpty()) {
            setStatus("Enter username and password");
            return;
        }
        passwordInput.setText("");
        request("POST", "/api/login", "{\"username\":\"" + escape(username)
                + "\",\"password\":\"" + escape(password) + "\"}", response -> {
                    try {
                        token = new JSONObject(response).getString("token");
                        if (token.trim().isEmpty()) throw new IllegalStateException("Empty session token");
                        webUserJson = response;
                        getPreferences(0).edit().putString("chat_server", server).apply();
                        showMessengerModern();
                        loadChats();
                    } catch (Exception e) {
                        setStatus(e.getMessage());
                    }
                });
    }

    private void showMessenger() {
        LinearLayout root = column();
        status = new TextView(this);
        chatList = new ListView(this);
        messages = new TextView(this);
        messages.setPadding(12, 12, 12, 12);
        messageView = new WebView(this);
        messageView.setBackgroundColor(android.graphics.Color.rgb(5, 8, 14));
        messageView.getSettings().setJavaScriptEnabled(false);
        messageView.getSettings().setMediaPlaybackRequiresUserGesture(true);
        messageView.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loadAuthorizedMedia(request.getUrl().toString());
            }
        });
        heading(root, "Сообщения", "Выберите чат • действия доступны в меню");
        composer = input("Сообщение…", false);
        composer.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setMaxLines(4);
        messages.setText("Выберите чат из списка выше");
        messages.setTextIsSelectable(true);
        messages.setTextSize(16);
        Button send = new Button(this);
        send.setText("Отправить");
        Button attach = new Button(this);
        attach.setText("+");
        attach.setContentDescription("Прикрепить файл");
        LinearLayout composerRow = new LinearLayout(this);
        composerRow.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        composerRow.addView(attach, new LinearLayout.LayoutParams(-2, -2));
        composerRow.addView(send, new LinearLayout.LayoutParams(-2, -2));
        root.addView(status);
        root.addView(chatList, new LinearLayout.LayoutParams(-1, 0, 1));
        ScrollView conversation = new ScrollView(this);
        conversation.setFillViewport(true);
        conversation.addView(messageView);
        root.addView(conversation, new LinearLayout.LayoutParams(-1, 0, 2));
        root.addView(composerRow);
        Button actions = new Button(this);
        actions.setText("Действия • звонки • профиль");
        root.addView(actions);
        actions.setOnClickListener(view -> new AlertDialog.Builder(this)
                .setTitle("Действия")
                .setItems(new String[]{"Новый личный чат", "Мой профиль", "Обновить чаты",
                        "Аудио и видеосвязь", "История звонков", "Запланировать аудиозвонок",
                        "Запланировать видеозвонок", "Входящие звонки", "Принять звонок", "Завершить звонок", "Аудиозвонок", "Видеозвонок", "Выйти"},
                        (dialog, index) -> {
                            switch (index) {
                                case 0: chooseDirectChat(); break;
                                case 1: editProfile(); break;
                                case 2: loadChats(); loadMessages(); break;
                                case 3: openWebRtcClient(); break;
                                case 4: loadCallHistory(); break;
                                case 5: scheduleCall("audio"); break;
                                case 6: scheduleCall("video"); break;
                                case 7: checkIncomingCalls(); break;
                                case 8: acceptIncomingCall(); break;
                                case 9: endActiveCall(); break;
                                case 10: startCall("audio"); break;
                                case 11: startCall("video"); break;
                                case 12: request("POST", "/api/logout", null, ignored -> clearSession()); break;
                            }
                        }).show());
        setContentView(root);
        loadNotifications();
        if (!notificationPollStarted) {
            notificationPollStarted = true;
            scheduleNotificationPoll();
        }
        chatList.setOnItemClickListener((parent, view, position, id) -> {
            selectedChat = chatItems.get(position);
            composer.setHint("Сообщение в «" + selectedChat.name + "»");
            messages.setText("Загрузка переписки…");
            loadMessages();
        });
        send.setOnClickListener(view -> sendMessage());
        attach.setOnClickListener(view -> chooseAttachment());
        connectRealtime();
    }

    private void showMessengerModern() {
        LinearLayout root = column();
        root.setPadding(0, 0, 0, 0);
        root.setBackgroundColor(Color.rgb(245, 247, 250));
        status = new TextView(this);
        status.setTextColor(Color.rgb(92, 105, 117));
        status.setTextSize(12);
        status.setPadding(dp(16), dp(6), dp(16), dp(6));
        chatList = new ListView(this);
        chatList.setBackgroundColor(Color.rgb(245, 247, 250));
        chatList.setDivider(new android.graphics.drawable.ColorDrawable(Color.rgb(224, 230, 235)));
        chatList.setDividerHeight(1);
        messages = new TextView(this);
        messages.setVisibility(View.GONE);
        messageView = new WebView(this);
        messageView.setBackgroundColor(Color.rgb(245, 247, 250));
        messageView.getSettings().setJavaScriptEnabled(false);
        messageView.getSettings().setMediaPlaybackRequiresUserGesture(true);
        messageView.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loadAuthorizedMedia(request.getUrl().toString());
            }
        });

        LinearLayout topBar = new LinearLayout(this);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(8), dp(8), dp(8));
        topBar.setBackgroundColor(Color.rgb(7, 94, 84));
        TextView brand = new TextView(this);
        brand.setText("TLS Chat");
        brand.setTextColor(Color.WHITE);
        brand.setTextSize(21);
        brand.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        topBar.addView(brand, new LinearLayout.LayoutParams(0, dp(52), 1));
        Button actions = actionButton("⋮", "Actions, calls and profile");
        topBar.addView(actions, new LinearLayout.LayoutParams(dp(52), dp(52)));

        FrameLayout content = new FrameLayout(this);
        content.addView(chatList, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout conversation = column();
        conversation.setPadding(0, 0, 0, 0);
        conversation.setBackgroundColor(Color.rgb(245, 247, 250));
        conversation.setVisibility(View.GONE);
        LinearLayout chatBar = new LinearLayout(this);
        chatBar.setGravity(Gravity.CENTER_VERTICAL);
        chatBar.setPadding(dp(4), dp(4), dp(8), dp(4));
        chatBar.setBackgroundColor(Color.rgb(7, 94, 84));
        Button back = actionButton("‹", "Back to chats");
        back.setTextSize(30);
        chatBar.addView(back, new LinearLayout.LayoutParams(dp(52), dp(52)));
        TextView chatTitle = new TextView(this);
        chatTitle.setTextColor(Color.WHITE);
        chatTitle.setTextSize(17);
        chatTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        chatBar.addView(chatTitle, new LinearLayout.LayoutParams(0, -2, 1));
        Button chatActions = actionButton("⋮", "Current chat actions");
        chatBar.addView(chatActions, new LinearLayout.LayoutParams(dp(52), dp(52)));

        composer = input("Message", false);
        composer.setTextColor(Color.rgb(31, 41, 55));
        composer.setHintTextColor(Color.rgb(120, 130, 140));
        composer.setBackground(roundRect(Color.WHITE, Color.rgb(215, 222, 229), dp(22)));
        composer.setPadding(dp(16), dp(4), dp(16), dp(4));
        composer.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setMaxLines(4);
        Button attach = actionButton("+", "Attach file");
        attach.setTextColor(Color.rgb(7, 94, 84));
        attach.setTextSize(24);
        Button send = actionButton("➤", "Send message");
        send.setTextSize(20);
        send.setBackground(roundRect(Color.rgb(7, 94, 84), Color.rgb(7, 94, 84), dp(24)));
        LinearLayout composerRow = new LinearLayout(this);
        composerRow.setGravity(Gravity.CENTER_VERTICAL);
        composerRow.setPadding(dp(8), dp(6), dp(8), dp(6));
        composerRow.setBackgroundColor(Color.WHITE);
        composerRow.addView(attach, new LinearLayout.LayoutParams(dp(48), dp(48)));
        composerRow.addView(composer, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(dp(52), dp(48));
        sendParams.leftMargin = dp(6);
        composerRow.addView(send, sendParams);
        conversation.addView(chatBar, new LinearLayout.LayoutParams(-1, dp(60)));
        conversation.addView(messageView, new LinearLayout.LayoutParams(-1, 0, 1));
        conversation.addView(composerRow, new LinearLayout.LayoutParams(-1, -2));
        content.addView(conversation, new FrameLayout.LayoutParams(-1, -1));
        root.addView(topBar, new LinearLayout.LayoutParams(-1, dp(68)));
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        View.OnClickListener showActions = view -> showActionsDialog();
        actions.setOnClickListener(showActions);
        chatActions.setOnClickListener(showActions);
        back.setOnClickListener(view -> {
            conversation.setVisibility(View.GONE);
            chatList.setVisibility(View.VISIBLE);
            status.setText("Chats");
        });
        chatList.setOnItemClickListener((parent, view, position, id) -> {
            selectedChat = chatItems.get(position);
            chatTitle.setText(selectedChat.name);
            composer.setHint("Message in " + selectedChat.name);
            messages.setText("Loading conversation...");
            chatList.setVisibility(View.GONE);
            conversation.setVisibility(View.VISIBLE);
            loadMessages();
        });
        send.setOnClickListener(view -> sendMessage());
        attach.setOnClickListener(view -> chooseAttachment());
        loadNotifications();
        if (!notificationPollStarted) {
            notificationPollStarted = true;
            scheduleNotificationPoll();
        }
        connectRealtime();
    }

    private Button actionButton(String label, String description) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextColor(Color.WHITE);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(dp(48));
        button.setMinHeight(dp(48));
        button.setContentDescription(description);
        return button;
    }

    private GradientDrawable roundRect(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private void showActionsDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Actions")
                .setItems(new String[]{"New direct chat", "My profile", "Refresh chats", "Start audio call", "Start video call", "Schedule audio", "Schedule video", "Incoming calls", "Call history", "Logout"},
                        (dialog, index) -> {
                            switch (index) {
                                case 0: chooseDirectChat(); break;
                                case 1: editProfile(); break;
                                case 2: loadChats(); if (selectedChat != null) loadMessages(); break;
                                case 3: startCall("audio"); break;
                                case 4: startCall("video"); break;
                                case 5: scheduleCall("audio"); break;
                                case 6: scheduleCall("video"); break;
                                case 7: checkIncomingCalls(); break;
                                case 8: loadCallHistory(); break;
                                case 9: request("POST", "/api/logout", null, ignored -> clearSession()); break;
                                default: break;
                            }
                        }).show();
    }

    private void openWebRtcClient() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO},
                    WEBRTC_PERMISSION_REQUEST);
            return;
        }
        showWebRtcClient();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != WEBRTC_PERMISSION_REQUEST) return;
        if (grantResults.length == 2 && grantResults[0] == PackageManager.PERMISSION_GRANTED
                && grantResults[1] == PackageManager.PERMISSION_GRANTED) {
            if (token != null && !destroyed) showWebRtcClient();
        } else {
            setStatus("Camera and microphone permissions are required for calls");
        }
    }

    private void showWebRtcClient() {
        if (token == null || destroyed || webRtcView != null) return;
        WebView webView = new WebView(this);
        webRtcView = webView;
        final boolean[] sessionInjected = {false};
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                return !employeePage(request.getUrl().toString());
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                if ("about:blank".equals(url)) return;
                if (!employeePage(url)) { view.loadUrl("about:blank"); return; }
                if (!sessionInjected[0]) {
                    if (token == null || webUserJson == null) return;
                    sessionInjected[0] = true;
                    String script = "localStorage.setItem('tlsChatToken'," + JSONObject.quote(token)
                            + ");localStorage.setItem('tlsChatUser'," + JSONObject.quote(webUserJson) + ");";
                    view.evaluateJavascript(script, ignored -> view.reload());
                    return;
                }
                if (pendingCallChatId != null && pendingCallMediaType != null) {
                    String chatId = JSONObject.quote(pendingCallChatId);
                    String media = JSONObject.quote(pendingCallMediaType);
                    pendingCallChatId = null;
                    pendingCallMediaType = null;
                    view.evaluateJavascript("setTimeout(function(){if(window.openChat){openChat(" + chatId
                            + ");}setTimeout(function(){if(window.startCall){startCall(" + media + ");}},900);},250);", null);
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (sameOrigin(request.getOrigin().toString()) && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                            && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        List<String> allowed = new ArrayList<>();
                        for (String resource : request.getResources()) {
                            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)
                                    || PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) allowed.add(resource);
                        }
                        request.grant(allowed.toArray(new String[0]));
                    } else {
                        request.deny();
                    }
                });
            }
        });
        setContentView(webView);
        webView.loadUrl(server + "/");
    }

    @Override
    public void onBackPressed() {
        if (webRtcView != null) {
            webRtcView.evaluateJavascript("localStorage.removeItem('tlsChatToken');localStorage.removeItem('tlsChatUser');", null);
            webRtcView.destroy();
            webRtcView = null;
            if (realtimeSocket != null) {
                realtimeSocket.close();
                realtimeSocket = null;
            }
            realtimeConnecting = false;
            showMessenger();
            loadChats();
            loadMessages();
            return;
        }
        super.onBackPressed();
    }

    private void loadChats() {
        request("GET", "/api/chats", null, response -> {
            try {
                JSONArray array = new JSONArray(response);
                chatItems.clear();
                for (int i = 0; i < array.length(); i++) {
                    JSONObject item = array.getJSONObject(i);
                    ChatItem chat = new ChatItem(item.getString("id"), item.getString("name"));
                    chatItems.add(chat);
                }
                chatList.setAdapter(new ChatAdapter());
                subscribeRealtimeChats();
                setStatus("Connected · " + chatItems.size() + " chats");
            } catch (Exception e) {
                setStatus(e.getMessage());
            }
        });
    }

    private void updateProfessionChoices(android.widget.Spinner profession, String workplace) {
        Map<String, String[]> roles = new LinkedHashMap<>();
        roles.put("Высшее руководство", new String[]{"Помощник руководителя", "Руководитель направления", "Заместитель директора", "Генеральный директор"});
        roles.put("Разработка движка", new String[]{"Стажёр-инженер", "Инженер-программист", "Ведущий инженер", "Главный инженер", "Руководитель отдела"});
        roles.put("Разработка интеграций и портирования", new String[]{"Стажёр специалиста по интеграциям", "Специалист по интеграциям", "Ведущий специалист", "Руководитель направления"});
        roles.put("Геймдизайн", new String[]{"Стажёр геймдизайнера", "Помощник геймдизайнера", "Геймдизайнер", "Ведущий геймдизайнер", "Руководитель отдела геймдизайна"});
        roles.put("Арт и анимация", new String[]{"Стажёр художника", "Ассистент художника", "Художник", "Ведущий художник", "Арт-директор"});
        roles.put("Нарратив и сценарий", new String[]{"Стажёр сценариста", "Ассистент сценариста", "Сценарист", "Редактор сценария", "Ведущий сценарист", "Руководитель нарративной группы"});
        roles.put("Звук", new String[]{"Стажёр звукорежиссёра", "Ассистент звукорежиссёра", "Звукорежиссёр", "Ведущий звукорежиссёр", "Руководитель звукового отдела"});
        roles.put("Локализация и адаптация", new String[]{"Стажёр переводчика", "Ассистент переводчика", "Переводчик", "Редактор локализации", "Ведущий редактор", "Руководитель локализации"});
        roles.put("Техподдержка", new String[]{"Стажёр специалиста поддержки", "Специалист поддержки", "Старший специалист поддержки", "Руководитель группы поддержки", "Руководитель отдела поддержки"});
        roles.put("Кибербезопасность", new String[]{"Стажёр специалиста по безопасности", "Специалист по безопасности", "Старший специалист по безопасности", "Руководитель отдела безопасности"});
        roles.put("Оборудование и закупки", new String[]{"Стажёр специалиста по закупкам", "Специалист по закупкам", "Старший специалист по закупкам", "Руководитель отдела закупок"});
        roles.put("HR", new String[]{"Стажёр HR", "HR-специалист", "Старший HR-специалист", "Руководитель отдела кадров", "HR-директор"});
        roles.put("QA", new String[]{"Стажёр тестировщика", "Тестировщик", "Старший тестировщик", "Ведущий тестировщик", "Руководитель отдела качества"});
        roles.put("Управление проектами", new String[]{"Стажёр менеджера проектов", "Ассистент менеджера проектов", "Менеджер проекта", "Старший менеджер проектов", "Руководитель проектов"});
        String[] values = roles.get(workplace);
        if (values == null) values = new String[]{"Сначала выберите направление"};
        profession.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, values));
    }

    private String renderMessagesHtml(JSONArray array) {
        StringBuilder page = new StringBuilder("<html><meta name='viewport' content='width=device-width'><style>body{background:#f5f7fa;color:#17202a;font-family:Tahoma,Verdana,sans-serif;font-size:14px;padding:10px} .msg{background:#fff;border:1px solid #e3e8ed;border-radius:12px;padding:10px;margin:7px 0;word-wrap:break-word;box-shadow:0 1px 2px #dfe5ea} .name{color:#075e54;font-weight:bold} img,video{display:block;max-width:100%;max-height:280px;margin-top:6px;background:#e9eef2;border-radius:10px} video{width:360px} a{color:#168aad}</style><body>");
        Pattern filePattern = Pattern.compile("\\[file:(.+?)\\|(.+?)\\]");
        Pattern photoPattern = Pattern.compile("\\[photo:(.+?)\\]");
        for (int i = 0; i < array.length(); i++) {
            try {
                JSONObject message = array.getJSONObject(i);
                if (message.optBoolean("day")) { page.append("<p style='text-align:center;color:#7d8aa6'>").append(html(message.optString("day"))).append("</p>"); continue; }
                if (message.optBoolean("sys")) { page.append("<p style='text-align:center;color:#7d8aa6'>").append(html(message.optString("sys"))).append("</p>"); continue; }
                String body = html(message.optString("text"));
                Matcher photo = photoPattern.matcher(body);
                body = photo.replaceAll("<img src=\\\"$1\\\" alt=\\\"Фото\\\">");
                Matcher file = filePattern.matcher(body);
                StringBuffer rendered = new StringBuffer();
                while (file.find()) {
                    String url = file.group(1), name = file.group(2);
                    String safeName = html(name);
                    String tag = name.matches("(?i).+\\.(mp4|webm|ogg|mov|m4v)$")
                            ? "<video controls preload='metadata' playsinline src='" + url + "'></video>"
                            : name.matches("(?i).+\\.(avif|gif|jpe?g|png|webp)$")
                            ? "<img src='" + url + "' alt='" + safeName + "'>"
                            : "<a href='" + url + "'>📎 " + safeName + "</a>";
                    file.appendReplacement(rendered, Matcher.quoteReplacement(tag));
                }
                file.appendTail(rendered);
                body = rendered.toString().replace("\n", "<br>");
                page.append("<div class='msg'><span class='name'>").append(html(message.optString("name", message.optString("from"))))
                        .append(":</span> ").append(body).append("</div>");
            } catch (Exception ignored) { }
        }
        return page.append("</body></html>").toString();
    }

    private WebResourceResponse loadAuthorizedMedia(String value) {
        if (server == null || token == null || value == null || !value.startsWith(server) || !value.contains("/api/files/")) return null;
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(value).openConnection();
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) return null;
            String type = connection.getContentType();
            if (type == null || type.isEmpty()) type = "application/octet-stream";
            return new WebResourceResponse(type.split(";", 2)[0], null, connection.getInputStream());
        } catch (Exception ignored) { return null; }
    }

    private static String html(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private void scheduleNotificationPoll() {
        final int generation = sessionGeneration;
        main.postDelayed(() -> {
            if (!destroyed && generation == sessionGeneration && token != null) {
                if (realtimeSocket == null || realtimeSocket.getReadyState() == ReadyState.CLOSED) {
                    connectRealtime();
                }
                loadNotifications();
                checkIncomingCalls();
                if (webRtcView == null) loadMessages();
                scheduleNotificationPoll();
            }
        }, 10000);
    }

    private void loadNotifications() {
        request("GET", "/api/notifications", null, response -> {
            try {
                JSONArray notifications = new JSONArray(response);
                for (int i = 0; i < notifications.length(); i++) {
                    JSONObject notification = notifications.getJSONObject(i);
                    String id = notification.getString("id");
                    if (!hasWindowFocus() || !shownNotifications.add(id)) continue;
                    String title = notification.optString("title");
                    String body = notification.optString("body");
                    String severity = notification.optString("severity");
                    if ("emergency".equals(severity)) {
                        new AlertDialog.Builder(this).setTitle("EMERGENCY: " + title)
                                .setMessage(body).setPositiveButton("OK", null).show();
                    } else {
                        setStatus(title + ": " + body);
                    }
                    request("POST", "/api/notifications/" + id + "/read", null, ignored -> { });
                }
            } catch (Exception e) {
                setStatus("Notification check failed: " + e.getMessage());
            }
        });
    }

    private void loadMessages() {
        if (selectedChat == null) return;
        final String chatId = selectedChat.id;
        request("GET", "/api/chats/" + Uri.encode(chatId), null, response -> {
            if (selectedChat == null || !chatId.equals(selectedChat.id)) return;
            try {
                JSONArray array = new JSONArray(response);
                StringBuilder text = new StringBuilder();
                for (int i = 0; i < array.length(); i++) {
                    JSONObject message = array.getJSONObject(i);
                    text.append(message.optString("name", message.optString("from")))
                            .append(": ").append(message.optString("text")).append('\n');
                }
                messageView.loadDataWithBaseURL(server + "/", renderMessagesHtml(array), "text/html", "UTF-8", null);
                sendRealtimeRead(selectedChat.id);
            } catch (Exception e) {
                setStatus(e.getMessage());
            }
        });
    }

    private void connectRealtime() {
        if (token == null || token.trim().isEmpty() || (realtimeSocket != null
                && realtimeSocket.getReadyState() != ReadyState.CLOSED) || realtimeConnecting) return;
        realtimeConnecting = true;
        final int generation = sessionGeneration;
        request("POST", "/api/realtime-ticket", null, response -> {
            try {
                String ticket = new JSONObject(response).getString("ticket");
                String websocketBase = server.replaceFirst("^https", "wss").replaceFirst("^http", "ws");
                URI endpoint = URI.create(websocketBase + "/ws/?ticket="
                        + URLEncoder.encode(ticket, StandardCharsets.UTF_8.name()));
                realtimeSocket = new WebSocketClient(endpoint) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    main.post(() -> {
                        if (destroyed || generation != sessionGeneration || realtimeSocket != this) return;
                        realtimeConnecting = false;
                        setStatus("Realtime connected");
                        subscribeRealtimeChats();
                    });
                }

                @Override
                public void onMessage(String message) {
                    main.post(() -> {
                        if (destroyed || generation != sessionGeneration || realtimeSocket != this) return;
                        try {
                            JSONObject event = new JSONObject(message);
                            String type = event.optString("type");
                            if ("message".equals(type) && selectedChat != null
                                    && selectedChat.id.equals(event.optString("chatId"))) {
                                loadMessages();
                            } else if ("delivered".equals(type)) {
                                setStatus("Message delivered");
                            } else if ("presence".equals(type)) {
                                loadChats();
                            } else if ("notification".equals(type)) {
                                loadNotifications();
                            } else if ("typing".equals(type)) {
                                setStatus("Typing: " + event.optString("name"));
                            }
                        } catch (Exception ignored) {
                        }
                    });
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    main.post(() -> {
                        if (destroyed || generation != sessionGeneration || realtimeSocket != this) return;
                        realtimeConnecting = false;
                        setStatus("Realtime unavailable; REST fallback active");
                    });
                }

                @Override
                public void onError(Exception exception) {
                    main.post(() -> {
                        if (destroyed || generation != sessionGeneration || realtimeSocket != this) return;
                        realtimeConnecting = false;
                        setStatus("Realtime unavailable; REST fallback active");
                    });
                }
                };
                realtimeSocket.connect();
            } catch (Exception e) {
                realtimeConnecting = false;
                setStatus("Invalid realtime server URL; REST fallback active");
            }
        });
    }

    private void subscribeRealtimeChats() {
        if (realtimeSocket == null || !realtimeSocket.isOpen()) return;
        for (ChatItem chat : chatItems) {
            realtimeSocket.send("{\"type\":\"subscribe\",\"chatId\":\""
                    + escape(chat.id) + "\"}");
        }
    }

    private void sendRealtimeRead(String chatId) {
        if (!"anonymous".equals(chatId) && realtimeSocket != null && realtimeSocket.isOpen()) {
            realtimeSocket.send("{\"type\":\"read\",\"chatId\":\""
                    + escape(chatId) + "\"}");
        }
    }

    private void chooseDirectChat() {
        request("GET", "/api/users", null, response -> {
            try {
                JSONArray users = new JSONArray(response);
                if (users.length() == 0) {
                    setStatus("No approved employees available");
                    return;
                }
                String[] labels = new String[users.length()];
                for (int i = 0; i < users.length(); i++) {
                    JSONObject user = users.getJSONObject(i);
                    labels[i] = user.optString("displayName") + " · "
                            + user.optString("profession") + " · " + user.optString("workplace")
                            + " (" + user.optString("username") + ")";
                }
                new AlertDialog.Builder(this)
                        .setTitle("Choose an employee")
                        .setItems(labels, (dialog, which) -> {
                            try {
                                String username = users.getJSONObject(which).getString("username");
                                request("POST", "/api/chats/direct",
                                        "{\"username\":\"" + escape(username) + "\"}", responseBody -> {
                                            setStatus("Direct chat opened");
                                            loadChats();
                                        });
                            } catch (Exception e) {
                                setStatus(e.getMessage());
                            }
                        }).show();
            } catch (Exception e) {
                setStatus(e.getMessage());
            }
        });
    }

    private void editProfile() {
        request("GET", "/api/profile", null, response -> {
            try {
                JSONObject profile = new JSONObject(response);
                EditText about = input("About me", false);
                about.setText(profile.optString("about"));
                String[] presenceValues = {"online", "away", "busy", "offline"};
                int selected = 0;
                for (int i = 0; i < presenceValues.length; i++) {
                    if (presenceValues[i].equals(profile.optString("presence"))) selected = i;
                }
                final int defaultPresence = selected;
                new AlertDialog.Builder(this)
                        .setTitle("About me")
                        .setView(about)
                        .setSingleChoiceItems(presenceValues, defaultPresence, null)
                        .setPositiveButton("Save", (dialog, which) -> {
                            int choice = ((AlertDialog) dialog).getListView().getCheckedItemPosition();
                            if (choice < 0 || choice >= presenceValues.length) choice = defaultPresence;
                            request("PUT", "/api/profile", "{\"about\":\"" + escape(about.getText().toString())
                                    + "\",\"presence\":\"" + presenceValues[choice] + "\"}",
                                    ignored -> setStatus("Profile saved"));
                        }).setNegativeButton("Cancel", null).show();
            } catch (Exception e) {
                setStatus(e.getMessage());
            }
        });
    }

    private void sendMessage() {
        if (selectedChat == null || composer.getText().toString().trim().isEmpty()) return;
        String text = composer.getText().toString();
        final String chatId = selectedChat.id;
        request("POST", "/api/chats/" + selectedChat.id + "/messages",
                "{\"text\":\"" + escape(text) + "\"}", response -> {
                    if (selectedChat != null && chatId.equals(selectedChat.id)
                            && text.equals(composer.getText().toString())) composer.setText("");
                    loadMessages();
                });
    }

    private void chooseAttachment() {
        if (selectedChat == null) {
            setStatus("Select a chat first");
            return;
        }
        attachmentChatId = selectedChat.id;
        attachmentGeneration = sessionGeneration;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(intent, FILE_REQUEST);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != FILE_REQUEST || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        if (token == null || attachmentChatId == null || attachmentGeneration != sessionGeneration) return;
        final String uploadChatId = attachmentChatId;
        final String uploadServer = server, uploadToken = token;
        final int uploadGeneration = sessionGeneration;
        attachmentChatId = null;
        Uri uri = data.getData();
        executor.execute(() -> {
            try {
                byte[] bytes;
                try (java.io.InputStream input = getContentResolver().openInputStream(uri);
                     ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    if (input == null) throw new IllegalStateException("Could not open file");
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        output.write(buffer, 0, read);
                        if (output.size() > 25 * 1024 * 1024) throw new IllegalArgumentException("Maximum file size is 25 MB");
                    }
                    bytes = output.toByteArray();
                }
                String name = uri.getLastPathSegment() == null ? "attachment" : uri.getLastPathSegment();
                String type = getContentResolver().getType(uri);
                if (type == null || type.trim().isEmpty()) type = "application/octet-stream";
                String response = requestBytes("POST", "/api/files?chatId=" + Uri.encode(uploadChatId),
                        bytes, name, type, uploadServer, uploadToken);
                JSONObject attachment = new JSONObject(response);
                String uploadedName = attachment.optString("name", name);
                String uploadedUrl = attachment.optString("url", "");
                main.post(() -> {
                if (destroyed || uploadGeneration != sessionGeneration) return;
                request("POST", "/api/chats/" + Uri.encode(uploadChatId) + "/messages",
                        "{\"text\":\"[file:" + escape(uploadedUrl) + "|" + escape(uploadedName) + "]\"}",
                        ignored -> { setStatus("Uploaded: " + uploadedName); loadMessages(); });
                });
            } catch (Exception e) {
                setStatus(e.getMessage());
            }
        });
    }

    private void request(String method, String path, String body, java.util.function.Consumer<String> success) {
        if (destroyed || executor.isShutdown()) return;
        final String base = server, auth = token;
        final int generation = sessionGeneration;
        executor.execute(() -> {
            HttpURLConnection connection = null;
            try {
                if (destroyed || generation != sessionGeneration) return;
                connection = (HttpURLConnection) new URL(base + path).openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod(method);
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(15000);
                connection.setRequestProperty("Content-Type", "application/json");
                if (auth != null) connection.setRequestProperty("Authorization", "Bearer " + auth);
                if (body != null) {
                    connection.setDoOutput(true);
                    try (OutputStream output = connection.getOutputStream()) {
                        output.write(body.getBytes(StandardCharsets.UTF_8));
                    }
                }
                int code = connection.getResponseCode();
                if (code == 401 && auth != null) {
                    main.post(() -> {
                        if (!destroyed && generation == sessionGeneration) {
                            clearSession();
                            setStatus("Сессия истекла. Войдите снова.");
                        }
                    });
                    return;
                }
                java.io.InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
                if (stream == null) throw new IllegalStateException("HTTP " + code);
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String response = reader.lines().reduce("", (left, right) -> left + right);
                    if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code + ": " + response);
                    main.post(() -> {
                        if (!destroyed && generation == sessionGeneration) success.accept(response);
                    });
                }
            } catch (Exception e) {
                main.post(() -> {
                    if (!destroyed && generation == sessionGeneration) {
                        if (path.equals("/api/realtime-ticket")) realtimeConnecting = false;
                        setStatus(e.getMessage());
                    }
                });
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }
    private String requestBytes(String method, String path, byte[] body, String filename, String contentType, String base, String auth)
            throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(base + path).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod(method);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Content-Type", contentType);
        connection.setRequestProperty("X-Filename", filename);
        if (auth != null) connection.setRequestProperty("Authorization", "Bearer " + auth);
        connection.setDoOutput(true);
        try (OutputStream output = connection.getOutputStream()) {
            output.write(body);
        }
        int code = connection.getResponseCode();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                code >= 400 ? connection.getErrorStream() : connection.getInputStream(), StandardCharsets.UTF_8))) {
            String response = reader.lines().reduce("", (left, right) -> left + right);
            if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code + ": " + response);
            return response;
        }
    }

    private void loadCallHistory() {
        request("GET", "/api/calls/history?limit=20", null, response -> {
            try {
                JSONArray calls = new JSONArray(response);
                StringBuilder text = new StringBuilder("Call history:\n");
                for (int i = 0; i < calls.length(); i++) {
                    JSONObject call = calls.getJSONObject(i);
                    text.append(call.optString("mediaType")).append(" · ")
                            .append(call.optString("status")).append(" · ")
                            .append(call.optString("createdAt")).append('\n');
                }
                messages.setText(text.toString());
                setStatus("Call history loaded");
            } catch (Exception e) {
                setStatus(e.getMessage());
            }
        });
    }

    private void scheduleCall(String mediaType) {
        EditText delay = input("Minutes from now", false);
        delay.setText("10");
        new AlertDialog.Builder(this).setTitle("Schedule " + mediaType + " call")
                .setView(delay)
                .setPositiveButton("Schedule", (dialog, which) -> {
                    try {
                        long minutes = Long.parseLong(delay.getText().toString().trim());
                        if (minutes < 1 || minutes > 10080) throw new NumberFormatException();
                        scheduleCallNow(mediaType, minutes);
                    } catch (NumberFormatException e) {
                        setStatus("Enter a delay from 1 to 10080 minutes");
                    }
                }).setNegativeButton("Cancel", null).show();
    }

    private void scheduleCallNow(String mediaType, long delayMinutes) {
        if (selectedChat == null) {
            setStatus("Select a direct chat first");
            return;
        }
        request("GET", "/api/chats/" + selectedChat.id + "/peer", null, peerResponse -> {
            try {
                String peer = new JSONObject(peerResponse).getString("username");
                String body = "{\"chatId\":\"" + escape(selectedChat.id) +
                        "\",\"username\":\"" + escape(peer) +
                        "\",\"mediaType\":\"" + escape(mediaType) + "\",\"scheduledAt\":\"" +
                        Instant.now().plus(delayMinutes, ChronoUnit.MINUTES) + "\"}";
                request("POST", "/api/calls/scheduled", body,
                        response -> setStatus(mediaType + " call scheduled for " + delayMinutes + " minutes from now"));
            } catch (Exception e) {
                setStatus("Scheduling is available for direct chats only");
            }
        });
    }

    private void startCall(String mediaType) {
        if (selectedChat == null) {
            setStatus("Select a direct chat first");
            return;
        }
        pendingCallChatId = selectedChat.id;
        pendingCallMediaType = mediaType;
        setStatus("Opening " + mediaType + " call...");
        openWebRtcClient();
    }

    private void checkIncomingCalls() {
        request("GET", "/api/calls/incoming", null, response -> {
            try {
                JSONArray calls = new JSONArray(response);
                if (calls.length() == 0) {
                    setStatus("No incoming calls");
                    return;
                }
                JSONObject call = calls.getJSONObject(0);
                incomingCallId = call.getString("id");
                setStatus("Incoming " + call.optString("mediaType") + " call; press Accept");
            } catch (Exception e) {
                setStatus(e.getMessage());
            }
        });
    }

    private void acceptIncomingCall() {
        if (incomingCallId == null) {
            setStatus("Check incoming calls first");
            return;
        }
        request("POST", "/api/calls/" + incomingCallId + "/events",
                "{\"type\":\"accept\",\"payload\":\"\"}", response -> {
                    activeCallId = incomingCallId;
                    incomingCallId = null;
                    setStatus("Call accepted; open WebRTC client for audio/video");
                });
    }

    private void endActiveCall() {
        if (activeCallId == null) {
            setStatus("No active call");
            return;
        }
        request("POST", "/api/calls/" + activeCallId + "/events",
                "{\"type\":\"end\",\"payload\":\"\"}", response -> {
                    activeCallId = null;
                    setStatus("Call ended");
                });
    }

    private void setStatus(String text) {
        main.post(() -> { if (!destroyed && status != null) status.setText(text == null ? "Unknown error" : text); });
    }

    private static boolean validServer(String value) {
        try {
            URI u = new URI(value);
            return "https".equals(u.getScheme()) && u.getHost() != null && u.getUserInfo() == null
                    && u.getQuery() == null && u.getFragment() == null
                    && (u.getPath().isEmpty() || "/".equals(u.getPath()));
        } catch (Exception e) { return false; }
    }

    private boolean sameOrigin(String value) {
        try {
            URI a = URI.create(server), b = URI.create(value);
            return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost())
                    && (a.getPort() < 0 ? 443 : a.getPort()) == (b.getPort() < 0 ? 443 : b.getPort());
        } catch (Exception e) { return false; }
    }

    private boolean employeePage(String value) {
        if (!sameOrigin(value)) return false;
        String path = Uri.parse(value).getPath();
        return path == null || !(path.toLowerCase(java.util.Locale.ROOT).contains("admin"));
    }

    private void clearSession() {
        sessionGeneration++;
        token = null;
        webUserJson = null;
        selectedChat = null;
        activeCallId = incomingCallId = attachmentChatId = null;
        chatItems.clear();
        shownNotifications.clear();
        main.removeCallbacksAndMessages(null);
        notificationPollStarted = false;
        realtimeConnecting = false;
        if (realtimeSocket != null) { realtimeSocket.close(); realtimeSocket = null; }
        if (webRtcView != null) { webRtcView.destroy(); webRtcView = null; }
        android.webkit.WebStorage.getInstance().deleteAllData();
        showLogin();
    }
    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private final class ChatAdapter extends BaseAdapter {
        @Override public int getCount() { return chatItems.size(); }
        @Override public Object getItem(int position) { return chatItems.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            ChatItem chat = chatItems.get(position);
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(8), dp(14), dp(8));
            row.setMinimumHeight(dp(76));
            row.setBackgroundColor(Color.WHITE);

            TextView avatar = new TextView(MainActivity.this);
            avatar.setText(initials(chat.name));
            avatar.setTextColor(Color.WHITE);
            avatar.setTextSize(17);
            avatar.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            avatar.setGravity(Gravity.CENTER);
            avatar.setBackground(circleColor(chat.name));
            row.addView(avatar, new LinearLayout.LayoutParams(dp(52), dp(52)));

            LinearLayout details = new LinearLayout(MainActivity.this);
            details.setOrientation(LinearLayout.VERTICAL);
            details.setGravity(Gravity.CENTER_VERTICAL);
            details.setPadding(dp(14), 0, 0, 0);
            TextView title = new TextView(MainActivity.this);
            title.setText(chat.name);
            title.setTextColor(Color.rgb(22, 32, 42));
            title.setTextSize(17);
            title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            TextView preview = new TextView(MainActivity.this);
            preview.setText("Tap to open conversation");
            preview.setTextColor(Color.rgb(103, 116, 128));
            preview.setTextSize(13);
            details.addView(title);
            details.addView(preview);
            row.addView(details, new LinearLayout.LayoutParams(0, -1, 1));
            return row;
        }
    }

    private String initials(String name) {
        String[] words = name == null ? new String[0] : name.trim().split("\\s+");
        if (words.length == 0 || words[0].isEmpty()) return "?";
        if (words.length == 1) return words[0].substring(0, 1).toUpperCase();
        return (words[0].substring(0, 1) + words[1].substring(0, 1)).toUpperCase();
    }

    private GradientDrawable circleColor(String value) {
        int[] colors = {Color.rgb(0, 137, 123), Color.rgb(35, 158, 217), Color.rgb(122, 91, 166), Color.rgb(232, 126, 4)};
        int index = Math.abs(value == null ? 0 : value.hashCode()) % colors.length;
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colors[index]);
        drawable.setShape(GradientDrawable.OVAL);
        return drawable;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(android.graphics.Color.rgb(8, 13, 23));
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        return layout;
    }

    private void heading(LinearLayout layout, String title, String subtitle) {
        TextView label = new TextView(this);
        label.setText(title);
        label.setTextSize(26);
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        label.setTextColor(android.graphics.Color.rgb(85, 243, 155));
        layout.addView(label);
        TextView description = new TextView(this);
        description.setText(subtitle);
        description.setTextColor(android.graphics.Color.rgb(125, 138, 166));
        description.setTextSize(14);
        description.setPadding(0, 8, 0, 24);
        layout.addView(description);
    }

    private void showForm(LinearLayout form) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(android.graphics.Color.rgb(8, 13, 23));
        scroll.addView(form);
        setContentView(scroll);
    }

    private EditText input(String hint, boolean password) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setMinHeight((int) (52 * getResources().getDisplayMetrics().density));
        input.setTextSize(16);
        input.setSaveEnabled(false);
        if (password) input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return input;
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n");
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        sessionGeneration++;
        token = null;
        if (webRtcView != null) { webRtcView.destroy(); webRtcView = null; }
        main.removeCallbacksAndMessages(null);
        if (realtimeSocket != null) realtimeSocket.close();
        executor.shutdownNow();
        super.onDestroy();
    }

    /** Java 8-compatible value object; Android's default source level does not support records. */
    private static final class ChatItem {
        private final String id;
        private final String name;

        private ChatItem(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }
}
