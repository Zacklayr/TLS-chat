package kz.zacklayr.tlschat.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.*;
import org.json.*;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Admin-only entry point. Credentials and session tokens never leave process memory. */
public final class AdminActivity extends Activity {
    private static final String[] ROLES = {"ceo", "department_lead", "global_write", "regional_write", "support_agent", "hidden_data", "manage_users", "manage_chats", "engine_lead", "integration_lead", "porting_lead", "support_lead", "cybersecurity_lead", "language_lead", "equipment_lead", "wellbeing_lead", "design_lead", "game_design_lead", "scenario_lead", "sound_lead"};
    private static final String[] ROLE_NAMES = {"CEO", "Руководитель отдела", "Запись в общий чат", "Запись в региональные чаты", "Агент поддержки", "Скрытые данные", "Управление пользователями", "Управление чатами", "Руководитель движка", "Руководитель интеграций", "Руководитель портирования", "Руководитель поддержки", "Руководитель кибербезопасности", "Руководитель локализации", "Руководитель оборудования", "Руководитель благополучия", "Руководитель дизайна", "Руководитель геймдизайна", "Руководитель сценария", "Руководитель звука"};
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String token = "", server = "";
    private boolean busy, destroyed;
    private LinearLayout root, content;
    private TextView message;
    private ProgressBar progress;
    private Runnable back;
    private volatile HttpURLConnection connection;
    interface Done { void accept(String value) throws Exception; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        login();
    }
    private int dp(int n) { return (int)(getResources().getDisplayMetrics().density * n); }
    private LinearLayout column() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); l.setBackgroundColor(0xff080d17); return l; }
    private void page(String title, Runnable parent) {
        back = parent;
        root = column(); root.setPadding(dp(16), dp(12), dp(16), dp(12)); root.setBackgroundColor(0xff080d17);
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(dp(16) + insets.getSystemWindowInsetLeft(), dp(12) + insets.getSystemWindowInsetTop(), dp(16) + insets.getSystemWindowInsetRight(), dp(12) + insets.getSystemWindowInsetBottom());
            return insets;
        });
        TextView heading = text(root, title); heading.setTextSize(24); heading.setTextColor(0xff55f39b);
        if (parent != null) button(root, "‹ Назад", parent);
        message = text(root, ""); message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setIndeterminate(true); root.addView(progress); progress.setVisibility(View.GONE);
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        content = column(); scroll.addView(content);
    }
    private TextView text(LinearLayout into, String value) {
        TextView t = new TextView(this); t.setText(value); t.setTextSize(16); t.setTextColor(0xffd6deeb); t.setPadding(0, dp(7), 0, dp(7)); into.addView(t); return t;
    }
    private Button button(LinearLayout into, String label, Runnable action) {
        Button b = new Button(this); b.setText(label); b.setAllCaps(false); b.setMinHeight(dp(48)); into.addView(b); b.setOnClickListener(v -> { if (!busy) { try { action.run(); } catch (Exception e) { error(e.getMessage()); } } }); return b;
    }
    private EditText field(String label, String value, boolean secret) {
        text(content, label); EditText e = new EditText(this); e.setText(value); e.setTextSize(16); e.setSingleLine(true);
        e.setInputType(secret ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_CLASS_TEXT);
        e.setSaveEnabled(false); e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO); content.addView(e); return e;
    }
    private Spinner choice(String label, String[] items, String selected) {
        text(content, label); Spinner s = new Spinner(this); s.setMinimumHeight(dp(48)); s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
        for (int i=0;i<items.length;i++) if (items[i].equals(selected)) s.setSelection(i);
        content.addView(s); return s;
    }
    private String[] withCurrent(String[] choices, String current) { if(Arrays.asList(choices).contains(current)) return choices; String[] result=Arrays.copyOf(choices,choices.length+1); result[choices.length]=current; return result; }
    private String val(EditText e) { return e.getText().toString().trim(); }
    private void error(String s) { message.setTextColor(0xffff6b7a); message.setText(s == null ? "Не удалось выполнить действие" : s); }
    private void notice(String s) { message.setTextColor(0xff55f39b); message.setText(s); }
    private void enable(View v, boolean enabled) { v.setEnabled(enabled); if(v instanceof ViewGroup) for(int i=0;i<((ViewGroup)v).getChildCount();i++) enable(((ViewGroup)v).getChildAt(i), enabled); }
    private void confirm(String title, String body, Runnable action) { new AlertDialog.Builder(this).setTitle(title).setMessage(body).setNegativeButton("Отмена", null).setPositiveButton("Подтвердить", (d,w) -> action.run()).show(); }
    private static JSONObject json(String... pairs) { JSONObject j=new JSONObject(); try { for(int i=0;i<pairs.length;i+=2) j.put(pairs[i],pairs[i+1]); } catch(JSONException e) { throw new IllegalArgumentException(e); } return j; }
    private static String path(String s) { try { return URLEncoder.encode(s,"UTF-8").replace("+","%20"); } catch(Exception e) { throw new IllegalArgumentException(e); } }
    private void request(String method, String path, JSONObject body, Done done) {
        if(busy) return;
        busy=true; enable(root,false); progress.setVisibility(View.VISIBLE); notice("Выполняется запрос…");
        final String base=server, auth=token;
        io.execute(() -> {
            try {
                String response = exchange(base, auth, method, path, body);
                runOnUiThread(() -> { if(destroyed) return; busy=false; enable(root,true); progress.setVisibility(View.GONE); notice(""); try { done.accept(response); } catch(Exception e) { error("Некорректный ответ сервера: " + e.getMessage()); } });
            } catch(Exception e) {
                runOnUiThread(() -> { if(destroyed) return; busy=false; enable(root,true); progress.setVisibility(View.GONE);
                    if(e instanceof ApiError && ((ApiError)e).status==401 && !auth.isEmpty()) { token=""; login(); error("Сессия истекла. Войдите снова."); }
                    else error(friendly(e) + (method.equals("POST") ? "\nЕсли связь прервалась, проверьте результат перед повтором." : ""));
                });
            }
        });
    }
    private String exchange(String base, String auth, String method, String path, JSONObject body) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL(base+path).openConnection(); connection=c;
        try {
            c.setConnectTimeout(15000); c.setReadTimeout(25000); c.setInstanceFollowRedirects(false); c.setRequestMethod(method); c.setRequestProperty("Accept","application/json");
            if(!auth.isEmpty()) c.setRequestProperty("Authorization","Bearer "+auth);
            if(body!=null) { c.setDoOutput(true); c.setRequestProperty("Content-Type","application/json; charset=utf-8"); try(OutputStream out=c.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); } }
            int status=c.getResponseCode(); String response=""; InputStream stream=status>=400?c.getErrorStream():c.getInputStream();
            if(stream!=null) try(InputStream in=stream; ByteArrayOutputStream out=new ByteArrayOutputStream()) { byte[] buf=new byte[4096]; int n; while((n=in.read(buf))!=-1) { if(out.size()+n>8*1024*1024) throw new IOException("Ответ сервера слишком велик"); out.write(buf,0,n); } response=out.toString("UTF-8"); }
            if(status<200 || status>=300) { String detail=""; try { detail=new JSONObject(response).optString("error"); } catch(JSONException ignored) {} throw new ApiError(status,detail); }
            return response;
        } finally { c.disconnect(); connection=null; }
    }
    private static final class ApiError extends IOException { final int status; ApiError(int status,String s) { super(s); this.status=status; } }
    private String friendly(Exception e) {
        if(e instanceof ApiError) { int s=((ApiError)e).status; String prefix=s==401?"Неверный логин или пароль":s==403?"Доступ запрещён":s==503?"Сервис не настроен или временно недоступен":s==400?"Проверьте введённые данные":"Ошибка сервера HTTP "+s; return prefix+(e.getMessage().isEmpty()?"":"\n"+e.getMessage()); }
        if(e instanceof javax.net.ssl.SSLException) return "Не удалось проверить TLS-сертификат сервера.";
        if(e instanceof java.net.SocketTimeoutException) return "Сервер не ответил вовремя.";
        return "Ошибка соединения. Проверьте адрес сервера и подключение к сети.";
    }
    private void login() {
        page("TLS Chat · Администратор",null);
        text(content,"Вход только для администратора сервера");
        EditText host=field("HTTPS-адрес сервера",getPreferences(0).getString("admin_server","https://avengers-chat-8022390115f6.herokuapp.com"),false);
        host.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        EditText user=field("Логин администратора","",false), password=field("Пароль","",true);
        button(content,"Войти",() -> {
            try { URI u=new URI(val(host)); if(!"https".equalsIgnoreCase(u.getScheme()) || u.getHost()==null || u.getUserInfo()!=null || u.getQuery()!=null || u.getFragment()!=null || !(u.getPath().isEmpty()||u.getPath().equals("/"))) throw new Exception(); server=val(host).replaceAll("/+$",""); }
            catch(Exception e) { error("Укажите HTTPS-адрес сервера без пути, параметров и учётных данных."); return; }
            if(val(user).isEmpty()||password.length()==0) { error("Введите логин и пароль."); return; }
            JSONObject body=json("username",val(user),"password",password.getText().toString()); password.setText("");
            request("POST","/api/admin/login",body,r -> { String t=new JSONObject(r).getString("token"); if(t.isEmpty()) throw new JSONException("Нет токена"); token=t; getPreferences(0).edit().putString("admin_server",server).apply(); home(); });
        });
    }
    private void home() {
        page("Панель администратора",null); text(content,server);
        button(content,"Пользователи",this::users); button(content,"Заявки на регистрацию",this::registrations); button(content,"Чаты и участники",this::chats); button(content,"Уведомления",this::notifications); button(content,"GitHub · коммиты",this::github);
        button(content,"Выйти",() -> confirm("Выйти из панели?","Серверная сессия будет отозвана.",() -> request("POST","/api/logout",null,r -> { token=""; login(); notice("Вы вышли. Серверная сессия отозвана."); })));
    }
    private List<CheckBox> roles(String selected, boolean registration) {
        text(content,"Роли и разрешения"); Set<String> active=new HashSet<>(Arrays.asList(selected.split(","))); List<CheckBox> boxes=new ArrayList<>();
        for(int i=0;i<ROLES.length;i++) { if(registration&&i==0) continue; CheckBox b=new CheckBox(this); b.setText(ROLE_NAMES[i]+" · "+ROLES[i]); b.setTag(ROLES[i]); b.setChecked(active.contains(ROLES[i])); content.addView(b); boxes.add(b); } return boxes;
    }
    private String selected(List<CheckBox> boxes) { List<String> values=new ArrayList<>(); for(CheckBox b:boxes) if(b.isChecked()) values.add((String)b.getTag()); return String.join(",",values); }
    private void users() {
        page("Пользователи",this::home); button(content,"Обновить",this::users);
        request("GET","/api/admin/users",null,r -> {
            JSONArray all=new JSONArray(r); EditText query=field("Поиск: имя, логин, отдел, регион","",false); Spinner filter=choice("Статус",new String[]{"Все","APPROVED","SUSPENDED","PENDING"},"Все"); LinearLayout list=column(); content.addView(list);
            Runnable render=() -> { list.removeAllViews(); int count=0; String q=val(query).toLowerCase(Locale.ROOT); for(int i=0;i<all.length();i++) { JSONObject u=all.optJSONObject(i); if(u==null) continue; String status=u.optString("status"); if(!filter.getSelectedItem().equals("Все")&&!filter.getSelectedItem().equals(status)) continue; if(!(u.optString("displayName")+" "+u.optString("username")+" "+u.optString("profession")+" "+u.optString("workplace")+" "+u.optString("region")).toLowerCase(Locale.ROOT).contains(q)) continue; count++; button(list,u.optString("displayName")+" (@"+u.optString("username")+")\n"+status,() -> user(u)); } if(count==0) text(list,"Пользователи не найдены"); };
            query.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int a,int c,int f){} public void onTextChanged(CharSequence s,int a,int b,int c){render.run();} public void afterTextChanged(Editable e){}});
            filter.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onItemSelected(AdapterView<?> p,View v,int i,long id){render.run();}public void onNothingSelected(AdapterView<?> p){}}); render.run();
        });
    }
    private void user(JSONObject u) {
        page(u.optString("displayName"),this::users); text(content,"@"+u.optString("username")+"\n"+u.optString("profession")+" · "+u.optString("workplace")+" · "+u.optString("region")+"\n"+u.optString("about")+"\nПрисутствие: "+u.optString("presence")+"\nТекущий статус: "+u.optString("status"));
        Spinner status=choice("Новый статус",new String[]{"APPROVED","SUSPENDED"},u.optString("status")); EditText password=field("Новый временный пароль (8–128 символов; пусто — не менять)","",true); List<CheckBox> boxes=roles(u.optString("permissions"),false);
        button(content,"Сохранить доступ",() -> { String p=password.getText().toString(); if(!p.isEmpty()&&(p.trim().isEmpty()||p.length()<8||p.length()>128)) { error("Временный пароль должен содержать 8–128 символов и не быть пустым."); return; }
            confirm("Изменить доступ?","Пользователь: @"+u.optString("username")+"\nСтатус: "+status.getSelectedItem()+"\nБудут применены выбранные роли"+(p.isEmpty()?"":" и новый пароль")+".",() -> { JSONObject body=json("status",status.getSelectedItem().toString(),"permissions",selected(boxes),"temporaryPassword",p); password.setText(""); request("POST","/api/admin/users/"+path(u.optString("username")),body,r -> { user(new JSONObject(r)); notice("Доступ обновлён"); }); });
        });
    }
    private void registrations() {
        page("Заявки · ожидают решения",this::home); button(content,"Обновить",this::registrations);
        request("GET","/api/admin/registrations",null,r -> { JSONArray a=new JSONArray(r); if(a.length()==0) text(content,"Новых заявок нет"); for(int i=0;i<a.length();i++){ JSONObject j=a.getJSONObject(i); button(content,j.optString("fullName")+"\n"+j.optString("profession")+" · "+j.optString("createdAt"),() -> registration(j)); } });
    }
    private void registration(JSONObject j) {
        page("Заявка: "+j.optString("fullName"),this::registrations); text(content,"ID: "+j.optString("id")+"\nСоздана: "+j.optString("createdAt")+"\nСтатус: "+j.optString("status"));
        String[] keys={"fullName","profession","workplace","region","phone"}, labels={"ФИО","Профессия","Отдел / место работы","Регион","Телефон"}; List<EditText> inputs=new ArrayList<>(); for(int i=0;i<keys.length;i++) inputs.add(field(labels[i],j.optString(keys[i]),false));
        EditText username=field("Логин нового пользователя (3–32: A–Z, 0–9, _)","",false), password=field("Временный пароль (до 128 символов)","",true);
        text(content,"CEO можно назначить после одобрения в разделе пользователей."); List<CheckBox> boxes=roles(j.optString("permissions"),true);
        button(content,"Одобрить",() -> { if(!val(username).matches("[a-zA-Z0-9_]{3,32}")||password.getText().toString().trim().isEmpty()||password.length()>128) { error("Проверьте логин и временный пароль."); return; } for(EditText e:inputs) if(val(e).isEmpty()){error("Заполните все поля анкеты.");return;}
            confirm("Одобрить заявку?","Будет создан пользователь @"+val(username)+" с выбранными ролями.",() -> { JSONObject body=json("status","APPROVED","username",val(username),"password",password.getText().toString(),"permissions",selected(boxes)); try {for(int i=0;i<keys.length;i++) body.put(keys[i],val(inputs.get(i)));}catch(JSONException e){throw new IllegalStateException(e);} password.setText(""); request("POST","/api/admin/registrations/"+path(j.optString("id")),body,r -> { registrations(); }); });
        });
        button(content,"Отклонить",() -> confirm("Отклонить заявку?",j.optString("fullName"),() -> {password.setText(""); request("POST","/api/admin/registrations/"+path(j.optString("id")),json("status","REJECTED"),r -> registrations());}));
    }
    private void chats() {
        page("Чаты",this::home); button(content,"Создать чат",() -> chat(new JSONObject(),true)); button(content,"Обновить",this::chats);
        request("GET","/api/admin/chats",null,r -> { JSONArray a=new JSONArray(r); if(a.length()==0) text(content,"Чатов нет"); for(int i=0;i<a.length();i++){JSONObject j=a.getJSONObject(i);button(content,j.optString("name")+"\n"+j.optString("id"),()->chat(j,false));} });
    }
    private void chat(JSONObject j, boolean create) {
        page(create?"Новый чат":j.optString("name"),this::chats);
        if(!create) button(content,"Управление участниками",() -> members(j));
        text(content,"Правила задаются через запятую; пустые поля не ограничивают подбор. Сервер добавляет подходящих одобренных пользователей. Прежние участники автоматически не удаляются — используйте управление участниками.");
        Spinner type=choice("Тип чата",withCurrent(new String[]{"group","direct","support"},j.optString("type","group")),j.optString("type","group")); Spinner color=choice("Цвет",withCurrent(new String[]{"c-blue","c-green","c-purple","c-pink","c-orange"},j.optString("color","c-blue")),j.optString("color","c-blue")); String[] keys={"id","name","professionRule","workplaceRule","regionRule"}, labels={"ID чата (уникальный)","Название","Профессии","Отделы / места работы","Регионы"}; List<EditText> fields=new ArrayList<>();
        for(int i=0;i<keys.length;i++) { EditText e=field(labels[i],j.optString(keys[i],""),false); if(i==0&&!create) e.setKeyListener(null); fields.add(e); }
        List<CheckBox> boxes=roles(j.optString("writePermissions"),false);
        text(content,"Выбранные разрешения определяют право записи в чат.");
        button(content,"Сохранить чат",() -> { for(int i=0;i<2;i++) if(val(fields.get(i)).isEmpty()) {error("Заполните ID и название.");return;}
            confirm("Сохранить чат?",create?"ID должен быть уникальным. Если такой ID уже существует, сервер обновит его правила.":"Правила будут обновлены. Сервер добавит подходящих пользователей, но не удалит прежних участников.",() -> { JSONObject body=json("writePermissions",selected(boxes),"type",type.getSelectedItem().toString(),"color",color.getSelectedItem().toString());try{for(int i=0;i<keys.length;i++) body.put(keys[i],val(fields.get(i)));}catch(JSONException e){throw new IllegalStateException(e);} request("POST","/api/admin/chats",body,r->{chat(new JSONObject(r),false);notice("Чат сохранён");}); });
        });
    }
    private void members(JSONObject chat) {
        page("Участники: "+chat.optString("name"),() -> chat(chat,false)); String endpoint="/api/admin/chats/"+path(chat.optString("id"))+"/members";
        button(content,"Обновить",() -> members(chat));
        request("GET",endpoint,null,r -> { JSONArray a=new JSONArray(r); text(content,"Участников: "+a.length());
            for(int i=0;i<a.length();i++){String username=a.getString(i);button(content,"Удалить @"+username,()->confirm("Удалить из чата?","@"+username,()->request("POST",endpoint,json("username",username,"action","remove"),v->members(chat))));}
            button(content,"Добавить пользователя",() -> { page("Добавить участника",()->members(chat)); request("GET","/api/admin/users",null,users->{JSONArray all=new JSONArray(users);Set<String> existing=new HashSet<>();for(int i=0;i<a.length();i++)existing.add(a.getString(i));int count=0;for(int i=0;i<all.length();i++){JSONObject u=all.getJSONObject(i);String name=u.optString("username");if(!u.optString("status").equals("APPROVED")||existing.contains(name))continue;count++;button(content,u.optString("displayName")+" (@"+name+")",()->request("POST",endpoint,json("username",name,"action","add"),v->members(chat)));}if(count==0)text(content,"Нет доступных одобренных пользователей");}); });
        });
    }
    private void notifications() {
        page("Новое уведомление",this::home);
        Spinner mode=choice("Получатели",new String[]{"Конкретный пользователь","Все пользователи"},"Конкретный пользователь");
        EditText recipient=field("Логин получателя (для адресного уведомления)","",false); EditText title=field("Заголовок (до 160 символов)","",false), body=field("Текст (до 4000 символов)","",false); body.setSingleLine(false);body.setMinLines(4);body.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        Spinner severity=choice("Важность",new String[]{"Информация","Предупреждение","Экстренное"},"Информация"); Spinner expires=choice("Срок действия",new String[]{"Без срока","1 час","1 день","7 дней"},"Без срока");
        button(content,"Проверить и отправить",()->{boolean broadcast=mode.getSelectedItemPosition()==1;String to=broadcast?"":val(recipient);if(!broadcast&&to.isEmpty()){error("Укажите логин получателя.");return;}if(val(title).isEmpty()||title.length()>160||val(body).isEmpty()||body.length()>4000){error("Заголовок: 1–160 символов; текст: 1–4000.");return;}
            confirm(broadcast?"Отправить ВСЕМ пользователям?":"Отправить @"+to+"?",severity.getSelectedItem()+" · "+expires.getSelectedItem()+"\n"+val(title)+"\n\n"+val(body),()->request("POST","/api/admin/notifications",json("recipient",to,"title",val(title),"body",val(body),"severity",new String[]{"info","warning","emergency"}[severity.getSelectedItemPosition()],"expiresAt",expires.getSelectedItemPosition()==0?"":Instant.now().plusSeconds(new long[]{0,3600,86400,604800}[expires.getSelectedItemPosition()]).toString()),r->{notifications();notice("Уведомление отправлено");}));
        });
    }
    private void github() {
        page("GitHub · последние коммиты",this::home);button(content,"Обновить",this::github);
        request("GET","/api/admin/github/commits",null,r->{JSONArray a=new JSONArray(r);if(a.length()==0)text(content,"Коммитов нет");for(int i=0;i<a.length();i++){JSONObject j=a.getJSONObject(i);JSONObject c=j.optJSONObject("commit");String summary=c==null?"":c.optString("message");button(content,j.optString("sha").substring(0,Math.min(7,j.optString("sha").length()))+" · "+summary,()->commit(j));}});
    }
    private void commit(JSONObject j) {
        page("GitHub · коммит",this::github);text(content,j.optString("sha"));JSONObject c=j.optJSONObject("commit");text(content,c==null?"":c.optString("message"));if(c!=null&&c.optJSONObject("author")!=null)text(content,c.optJSONObject("author").optString("name")+" · "+c.optJSONObject("author").optString("date"));
        EditText comment=field("Комментарий к коммиту","",false);comment.setSingleLine(false);comment.setMinLines(3);
        button(content,"Опубликовать комментарий",()->{if(val(comment).isEmpty()){error("Введите комментарий.");return;}confirm("Опубликовать в GitHub?",val(comment),()->request("POST","/api/admin/github/commits/"+path(j.optString("sha"))+"/comments",json("body",val(comment)),r->{comment.setText("");notice("Комментарий опубликован");}));});
    }
    @Override public void onBackPressed() { if(busy){notice("Дождитесь завершения запроса…");return;}if(back!=null)back.run();else if(!token.isEmpty())home();else super.onBackPressed(); }
    @Override protected void onDestroy() { destroyed=true;token="";HttpURLConnection c=connection;if(c!=null)c.disconnect();io.shutdownNow();super.onDestroy(); }
}
