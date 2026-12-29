package me.linkmax.safetynote;

import android.Manifest;
import android.app.DownloadManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

import java.io.File;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public class MainActivity extends BridgeActivity {

    private static final String TAG = "SafetyNOTE";
    private static final int PERM_REQUEST_CODE = 100;

    // SharedPreferences — MyFirebaseMessagingService 와 동일한 파일명/키
    private static final String PREFS_NAME = "SafetyNotePrefs";
    private static final String KEY_JWT    = "authToken";
    private static final String KEY_SERVER = "serverUrl";

    // APK 다운로드 추적
    private long apkDownloadId = -1;
    private BroadcastReceiver downloadReceiver;

    // FCM 알림 탭 처리 — onCreate/onNewIntent에서 받아두고 onResume에서 실행
    private Intent pendingFcmIntent = null;

    // 첨부파일 다운로드: Thread 직접 다운로드 방식 (DownloadManager 미사용)

    // 알림 채널 (첨부파일 열기 안내용)
    private static final String ATTACH_NOTIF_CHANNEL = "attach_open";
    private static final int    ATTACH_NOTIF_ID      = 2001;

    // ── 런타임 요청 권한 목록 ─────────────────────────────────────────────────
    private static final String[] REQUIRED_PERMISSIONS;
    static {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        perms.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        REQUIRED_PERMISSIONS = perms.toArray(new String[0]);
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // ── FCM 알림 탭 Intent 저장 (처리는 onResume에서) ────────────────────
        // onCreate 시점에는 Capacitor Bridge/WebView가 아직 초기화되지 않음.
        // pendingFcmIntent에 저장해두고 onResume()에서 Bridge 준비 후 처리.
        if (getIntent() != null && getIntent().getStringExtra("fcm_type") != null) {
            pendingFcmIntent = getIntent();
            Log.d(TAG, "onCreate: FCM Intent 저장 (onResume에서 처리 예정) type=" + getIntent().getStringExtra("fcm_type"));
        }

        // 권한 요청
        requestMissingPermissions();

        // ── JS↔Java 브릿지 등록 ──────────────────────────────────────────────
        // window.SafetyNoteApp.saveAuthToken(token)  — 로그인 시 JWT 저장
        // window.SafetyNoteApp.clearAuthToken()      — 로그아웃 시 JWT 삭제
        // window.SafetyNoteApp.saveServerUrl(url)    — 서버 URL 저장 (www/index.html 연동)
        // MyFirebaseMessagingService 가 SharedPreferences("SafetyNotePrefs")에서
        // "authToken" / "serverUrl" 을 읽어 FCM 토큰 서버 등록에 사용.
        getBridge().getWebView().addJavascriptInterface(
            new SafetyNoteAppBridge(), "SafetyNoteApp"
        );
        Log.d(TAG, "JS 브릿지 등록 완료: window.SafetyNoteApp");

        // ── DownloadManager 완료 수신기 등록 ────────────────────────────────
        downloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                // APK 다운로드 완료만 처리 (첨부파일은 Thread 직접 다운로드 방식으로 변경됨)
                if (id == apkDownloadId && id != -1) {
                    Log.d(TAG, "APK 다운로드 완료: id=" + id);
                    installDownloadedApk(id);
                }
            }
        };

        // Android 13+ : RECEIVER_NOT_EXPORTED 플래그 필요
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(downloadReceiver,
                new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(downloadReceiver,
                new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE));
        }

        // 첨부파일 열기 알림 채널 생성 (Android 8.0+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                ATTACH_NOTIF_CHANNEL, "첨부파일 열기",
                NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("첨부파일 다운로드 완료 후 열기 안내");
            NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }

        // ── WebViewClient: BridgeWebViewClient 상속 ───────────────────────────
        // ✅ new WebViewClient() 대신 BridgeWebViewClient 사용
        //    → shouldInterceptRequest 가 부모(Bridge)에 위임되어 www/ 로컬 에셋 정상 서빙
        //    → ERR_CONNECTION_REFUSED 발생하지 않음
        getBridge().getWebView().setWebViewClient(new BridgeWebViewClient(getBridge()) {

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                Log.d(TAG, "URL 로딩 요청: " + url);

                // ── APK 다운로드: DownloadManager로 직접 처리 ───────────────
                // window.open(url, '_system') 또는 링크 클릭 모두 캐치
                if (url.endsWith(".apk") || url.contains(".apk?") || url.contains("/apk/")) {
                    Log.d(TAG, "APK 다운로드 요청: " + url);
                    startApkDownload(url);
                    return true;  // WebView에서 직접 로드하지 않음
                }

                // ── BUG-011: 첨부파일 다운로드 → 외부 앱으로 열기 ─────────
                // /api/attachments/{id}/download 패턴 감지
                if (url.contains("/api/attachments/") && url.contains("/download")) {
                    Log.d(TAG, "첨부파일 다운로드 요청: " + url);
                    openAttachmentExternally(url);
                    return true;
                }

                // ── 지도 앱 URL 스킴 ────────────────────────────────────────
                if (url.startsWith("tmap://"))     return launchExternalApp(url, "https://tmap.life/");
                if (url.startsWith("kakaomap://")) return launchExternalApp(url, "https://map.kakao.com/");
                // BUG-012: nmap:// → 네이버지도 앱 또는 시스템 브라우저로 열기
                if (url.startsWith("nmap://"))     return launchNaverMap(url);

                // BUG-012: 네이버지도 웹 URL → 시스템 브라우저 강제 실행
                // https://map.naver.com/ 이 WebView 내부에서 열리면 SafetyNOTE 복귀 불가
                if (url.startsWith("https://map.naver.com/") || url.startsWith("http://map.naver.com/")) {
                    Log.d(TAG, "네이버지도 웹 URL 감지 → 시스템 브라우저 강제 실행: " + url);
                    return launchInSystemBrowser(url);
                }

                // ── intent:// 스킴 ──────────────────────────────────────────
                if (url.startsWith("intent://")) {
                    try {
                        Intent intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                        if (getPackageManager().resolveActivity(intent, 0) != null) {
                            startActivity(intent);
                        } else {
                            String pkg = intent.getPackage();
                            if (pkg != null) {
                                startActivity(new Intent(Intent.ACTION_VIEW,
                                        Uri.parse("market://details?id=" + pkg)));
                            }
                        }
                        return true;
                    } catch (Exception e) {
                        Log.e(TAG, "intent:// 처리 실패: " + e.getMessage());
                        return false;
                    }
                }

                // ── 기타 외부 스킴 (tel, mailto 등) ────────────────────────
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                        return true;
                    } catch (Exception e) {
                        Log.e(TAG, "외부 스킴 처리 실패: " + url);
                        return false;
                    }
                }

                // ── http/https → Bridge에 위임 ──────────────────────────────
                return super.shouldOverrideUrlLoading(view, request);
            }

            /** 외부 앱 실행 → 미설치 시 웹 폴백 */
            private boolean launchExternalApp(String appUrl, String webFallbackUrl) {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(appUrl));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    return true;
                } catch (Exception e) {
                    Log.d(TAG, "앱 미설치, 웹으로 대체: " + webFallbackUrl);
                    try {
                        Intent webIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(webFallbackUrl));
                        webIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(webIntent);
                        return true;
                    } catch (Exception e2) {
                        Log.e(TAG, "웹 폴백도 실패: " + e2.getMessage());
                        return false;
                    }
                }
            }
        });
    }

    // ── BUG-012: 네이버지도 앱 또는 시스템 브라우저 실행 ────────────────────

    /**
     * nmap:// 스킴 처리
     * - 네이버지도 앱 설치됨 → 앱 직접 실행
     * - 미설치 → nmap URL에서 웹 URL 추출 후 시스템 브라우저로 강제 실행
     *   (WebView 내부 열기 방지 → SafetyNOTE 복귀 가능)
     */
    private boolean launchNaverMap(String nmapUrl) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(nmapUrl));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            Log.d(TAG, "네이버지도 앱 실행: " + nmapUrl);
            return true;
        } catch (Exception e) {
            // 네이버지도 미설치 → 웹 URL 추출 후 시스템 브라우저로
            Log.d(TAG, "네이버지도 미설치 → 웹 폴백: " + nmapUrl);
            String webUrl = extractNaverWebUrl(nmapUrl);
            return launchInSystemBrowser(webUrl);
        }
    }

    /**
     * nmap:// URL에서 검색어를 추출하여 네이버지도 웹 URL로 변환
     * 예) nmap://search?query=현장명&appname=me.linkmax.safetynote
     *   → https://map.naver.com/p/search/현장명
     */
    private String extractNaverWebUrl(String nmapUrl) {
        try {
            Uri uri = Uri.parse(nmapUrl);
            String query = uri.getQueryParameter("query");
            if (query != null && !query.isEmpty()) {
                return "https://map.naver.com/p/search/" + Uri.encode(query);
            }
            // lng/lat 좌표 방식
            String lng = uri.getQueryParameter("lng");
            String lat = uri.getQueryParameter("lat");
            if (lng != null && lat != null) {
                return "https://map.naver.com/p/search/" + lat + "," + lng;
            }
        } catch (Exception e) {
            Log.w(TAG, "nmap URL 파싱 실패: " + e.getMessage());
        }
        return "https://map.naver.com/";
    }

    /**
     * 시스템 브라우저(또는 외부 앱) 강제 실행
     * Intent.createChooser() 사용 → WebView가 핸들러 등록 방지
     * WebView 내부에서 열리지 않으므로 SafetyNOTE 복귀 가능
     */
    private boolean launchInSystemBrowser(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Intent chooser = Intent.createChooser(intent, "브라우저 선택");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(chooser);
            Log.d(TAG, "시스템 브라우저 강제 실행: " + url);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "시스템 브라우저 실행 실패: " + e.getMessage());
            return false;
        }
    }

    // ── BUG-011: 첨부파일 직접 다운로드 후 즉시 외부 앱으로 열기 ────────────

    /**
     * 첨부파일을 백그라운드 Thread로 직접 다운로드 → 완료 즉시 메인 스레드에서 Chooser 팝업
     *
     * ✅ DownloadManager 대신 HttpURLConnection 직접 사용
     *    - NAS 자체서명 인증서: http://...:3444 내부 포트로 변환 (SSL 우회)
     *    - 토큰: Authorization 헤더로 직접 전달
     *    - 다운로드 완료 즉시 runOnUiThread → createChooser → startActivity
     *    - BroadcastReceiver 없음 → Android 10+ 백그라운드 제한 없음
     */
    private void openAttachmentExternally(String url) {
        // ── 파일명 추출 ──────────────────────────────────────────────────────
        Uri uri = Uri.parse(url);
        String rawName = uri.getQueryParameter("filename");
        if (rawName == null || rawName.isEmpty()) {
            String path = uri.getPath();
            if (path != null && path.contains("/")) {
                String lastSeg = path.substring(path.lastIndexOf('/') + 1);
                rawName = lastSeg.isEmpty() ? "attachment" : lastSeg;
            } else {
                rawName = "attachment";
            }
        }
        final String fileName = rawName;

        // ── MIME 타입 결정 ───────────────────────────────────────────────────
        String ext = "";
        int dotIdx = fileName.lastIndexOf('.');
        if (dotIdx >= 0) ext = fileName.substring(dotIdx + 1).toLowerCase();
        String mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mimeType == null || mimeType.isEmpty()) mimeType = "application/octet-stream";
        final String mime = mimeType;

        // ── 저장 경로 ────────────────────────────────────────────────────────
        final File destFile = new File(
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName);
        if (destFile.exists()) destFile.delete();

        // ── NAS URL 변환: https:3443 → http:3444 ────────────────────────────
        String dlUrl = url;
        if (dlUrl.startsWith("https://") &&
            !dlUrl.contains("github.com") && !dlUrl.contains("githubusercontent.com")) {
            dlUrl = "http://" + dlUrl.substring(8);
            dlUrl = dlUrl.replaceAll(":3443(/|\\?|$)", ":3444$1");
        }
        // token 파라미터 추출 (Authorization 헤더용)
        final String tokenParam = Uri.parse(dlUrl).getQueryParameter("token");
        final String finalDlUrl = dlUrl;

        Log.d(TAG, "첨부파일 다운로드 시작: " + finalDlUrl + " → " + fileName + " [" + mime + "]");

        // UI에 다운로드 시작 알림
        runOnUiThread(() ->
            Toast.makeText(this, "\"" + fileName + "\" 불러오는 중...", Toast.LENGTH_SHORT).show()
        );

        // ── 백그라운드 Thread: 다운로드 ─────────────────────────────────────
        new Thread(() -> {
            try {
                URL urlObj = new URL(finalDlUrl);
                HttpURLConnection conn = (HttpURLConnection) urlObj.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                if (tokenParam != null && !tokenParam.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + tokenParam);
                }
                conn.connect();

                int code = conn.getResponseCode();
                Log.d(TAG, "첨부파일 HTTP 응답: " + code);
                if (code != HttpURLConnection.HTTP_OK) {
                    Log.e(TAG, "첨부파일 다운로드 실패: HTTP " + code);
                    runOnUiThread(() ->
                        Toast.makeText(this, "파일 다운로드 실패 (" + code + ")", Toast.LENGTH_LONG).show()
                    );
                    return;
                }

                // 파일 저장
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(destFile)) {
                    byte[] buf = new byte[8192];
                    int len;
                    while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
                }
                conn.disconnect();
                Log.d(TAG, "첨부파일 저장 완료: " + destFile.getAbsolutePath());

                // ── 메인 스레드: 즉시 파일 열기 Chooser 팝업 ─────────────
                runOnUiThread(() -> launchFileChooser(destFile, mime, fileName));

            } catch (Exception e) {
                Log.e(TAG, "첨부파일 다운로드 오류: " + e.getMessage(), e);
                runOnUiThread(() ->
                    Toast.makeText(this, "파일 열기 실패: " + e.getMessage(), Toast.LENGTH_LONG).show()
                );
            }
        }).start();
    }

    /**
     * 다운로드된 파일을 외부 앱으로 여는 Chooser 팝업 실행
     * - 메인 스레드에서 호출해야 함
     * - Android 7.0+: FileProvider URI 사용
     */
    private void launchFileChooser(File file, String mime, String fileName) {
        try {
            final Uri fileUri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                fileUri = FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", file);
            } else {
                fileUri = Uri.fromFile(file);
            }

            Intent viewIntent = new Intent(Intent.ACTION_VIEW);
            viewIntent.setDataAndType(fileUri, mime);
            viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            Intent chooser = Intent.createChooser(viewIntent, fileName + " 열기");
            startActivity(chooser);
            Log.d(TAG, "파일 열기 Chooser 실행: " + fileName);

        } catch (Exception e) {
            Log.e(TAG, "Chooser 실행 실패: " + e.getMessage(), e);
            Toast.makeText(this, "파일을 열 수 있는 앱이 없습니다", Toast.LENGTH_LONG).show();
        }
    }

    // openDownloadedFile, showOpenFileNotification — APK 전용 DownloadManager 완료 처리
    // 첨부파일은 openAttachmentExternally 의 Thread 방식으로 대체됨
    private void openDownloadedFile(long downloadId) {
        // APK DownloadManager 완료 처리만 남김 (첨부파일은 이 경로로 오지 않음)
        Log.d(TAG, "openDownloadedFile 호출 (APK 경로): id=" + downloadId);
    }

    private void showOpenFileNotification(Uri fileUri, String mime, String fileName) {
        try {
            Intent viewIntent = new Intent(Intent.ACTION_VIEW);
            viewIntent.setDataAndType(fileUri, mime);
            viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(viewIntent, fileName + " 열기");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getActivity(this, ATTACH_NOTIF_ID, chooser, flags);
            new NotificationCompat.Builder(this, ATTACH_NOTIF_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("첨부파일 다운로드 완료")
                .setContentText(fileName + " — 탭하여 열기")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build();
            Log.d(TAG, "알림 표시: " + fileName);
        } catch (Exception e) {
            Log.e(TAG, "알림 표시 실패: " + e.getMessage());
        }
    }

    // ── APK 다운로드 (Thread 직접 다운로드 — HTTPS 3443 자체서명 SSL 대응) ──────

    /**
     * Thread + HttpURLConnection(HttpsURLConnection)으로 APK 직접 다운로드
     *
     * ✅ [BUG-APK-DL] 근본 수정:
     *    - 기존 DownloadManager 방식은 자체서명 SSL 회피를 위해 :3443 → :3444 로 변환했으나,
     *      외부망에서 3444 포트가 닫혀 있는 경우 다운로드가 실패함.
     *    - 백그라운드 Thread에서 https://...:3443 으로 직접 접속하고,
     *      NAS 자체서명 호스트에 한해 커넥션 단위 SSL TrustManager를 적용하여 해결.
     *    - GitHub 등 외부 공인 호스트 리다이렉트(302)도 안전하게 추적.
     */
    private void startApkDownload(String url) {
        try {
            final File destFile = new File(
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "safetynote-update.apk"
            );
            if (destFile.exists()) {
                destFile.delete();
                Log.d(TAG, "기존 APK 삭제: " + destFile.getAbsolutePath());
            }

            // WebView JS에 다운로드 시작 알림
            getBridge().getWebView().post(() ->
                getBridge().getWebView().evaluateJavascript(
                    "if(window.onApkDownloadStarted) window.onApkDownloadStarted();", null)
            );

            // JWT 토큰 미리 읽기 (NAS 인증 필요 시 사용)
            android.content.SharedPreferences prefs =
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            final String jwt = prefs.getString(KEY_JWT, null);

            new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    String currentUrl = url;
                    int redirectCount = 0;

                    while (redirectCount < 5) {
                        URL urlObj = new URL(currentUrl);
                        conn = (HttpURLConnection) urlObj.openConnection();
                        conn.setRequestMethod("GET");
                        conn.setInstanceFollowRedirects(false);
                        conn.setConnectTimeout(20000);
                        conn.setReadTimeout(60000);

                        boolean isExternalTrustedHost =
                            currentUrl.contains("github.com") ||
                            currentUrl.contains("githubusercontent.com") ||
                            currentUrl.contains("objects.githubusercontent.com") ||
                            currentUrl.contains("releases.githubusercontent.com");

                        if (conn instanceof HttpsURLConnection && !isExternalTrustedHost) {
                            applyTrustAllToConnection((HttpsURLConnection) conn);
                        }

                        if (!isExternalTrustedHost && jwt != null && !jwt.isEmpty()) {
                            conn.setRequestProperty("Authorization", "Bearer " + jwt);
                        }

                        conn.connect();
                        int code = conn.getResponseCode();
                        if (code == HttpURLConnection.HTTP_MOVED_PERM
                                || code == HttpURLConnection.HTTP_MOVED_TEMP
                                || code == HttpURLConnection.HTTP_SEE_OTHER
                                || code == 307 || code == 308) {
                            String loc = conn.getHeaderField("Location");
                            conn.disconnect();
                            if (loc == null || loc.isEmpty()) {
                                throw new Exception("리다이렉트 Location 헤더 없음 (" + code + ")");
                            }
                            currentUrl = new URL(urlObj, loc).toString();
                            redirectCount++;
                            continue;
                        }

                        if (code != HttpURLConnection.HTTP_OK) {
                            throw new Exception("HTTP 오류 응답: " + code);
                        }
                        break;
                    }

                    if (conn == null) {
                        throw new Exception("HTTP 연결 생성 실패");
                    }

                    try (InputStream in = conn.getInputStream();
                         FileOutputStream out = new FileOutputStream(destFile)) {
                        byte[] buf = new byte[16384];
                        int len;
                        while ((len = in.read(buf)) != -1) {
                            out.write(buf, 0, len);
                        }
                        out.flush();
                    }
                    conn.disconnect();
                    conn = null;

                    if (!destFile.exists() || destFile.length() < 1024) {
                        throw new Exception("다운로드된 APK 파일이 비정상입니다: " + destFile.length() + " bytes");
                    }

                    Log.d(TAG, "APK 직접 다운로드 완료: " + destFile.getAbsolutePath()
                        + " (" + destFile.length() + " bytes)");

                    runOnUiThread(() -> launchApkFileInstall(destFile));

                } catch (Exception e) {
                    Log.e(TAG, "APK 직접 다운로드 실패: " + e.getMessage(), e);
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Exception ignored) {}
                    }
                    getBridge().getWebView().post(() ->
                        getBridge().getWebView().evaluateJavascript(
                            "if(window.onApkDownloadFailed) window.onApkDownloadFailed();", null)
                    );
                }
            }).start();

        } catch (Exception e) {
            Log.e(TAG, "APK 다운로드 시작 실패: " + e.getMessage(), e);
            getBridge().getWebView().post(() ->
                getBridge().getWebView().evaluateJavascript(
                    "if(window.onApkDownloadFailed) window.onApkDownloadFailed();", null)
            );
        }
    }

    /** 자체서명 SSL 인증서(NAS HTTPS 3443) 허용을 개별 HttpsURLConnection에만 적용 */
    private void applyTrustAllToConnection(HttpsURLConnection httpsConn) throws Exception {
        TrustManager[] trustAllCerts = new TrustManager[] {
            new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                public void checkServerTrusted(X509Certificate[] certs, String authType) {}
            }
        };
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, trustAllCerts, new SecureRandom());
        httpsConn.setSSLSocketFactory(sc.getSocketFactory());
        httpsConn.setHostnameVerifier(new HostnameVerifier() {
            public boolean verify(String hostname, SSLSession session) { return true; }
        });
    }

    /** 다운로드 완료된 APK 파일 설치 인텐트 실행 */
    private void launchApkFileInstall(File apkFile) {
        try {
            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Uri apkUri = FileProvider.getUriForFile(
                    MainActivity.this,
                    getPackageName() + ".fileprovider",
                    apkFile
                );
                installIntent.setDataAndType(apkUri,
                    "application/vnd.android.package-archive");
                installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Log.d(TAG, "FileProvider URI: " + apkUri.toString());
            } else {
                installIntent.setDataAndType(
                    Uri.fromFile(apkFile),
                    "application/vnd.android.package-archive"
                );
            }

            startActivity(installIntent);
            Log.d(TAG, "APK 설치 인텐트 실행 완료");
        } catch (Exception e) {
            Log.e(TAG, "APK 설치 실패: " + e.getMessage(), e);
            getBridge().getWebView().post(() ->
                getBridge().getWebView().evaluateJavascript(
                    "if(window.onApkDownloadFailed) window.onApkDownloadFailed();", null)
            );
        }
    }

    /**
     * 다운로드 완료 후 APK 설치 인텐트 실행
     *
     * ✅ Android 7.0+ : FileProvider URI 사용 (직접 file:// 불가 → FileUriExposedException)
     * ✅ Android 8.0+ : REQUEST_INSTALL_PACKAGES 권한 필요 (AndroidManifest에 추가됨)
     * ✅ file_paths.xml : res/xml/file_paths.xml 에 external-files-path 정의 필수
     */
    private void installDownloadedApk(long downloadId) {
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Query query = new DownloadManager.Query();
            query.setFilterById(downloadId);

            android.database.Cursor cursor = dm.query(query);
            if (cursor == null) {
                Log.e(TAG, "DownloadManager 쿼리 실패");
                return;
            }

            if (!cursor.moveToFirst()) {
                Log.e(TAG, "DownloadManager 결과 없음");
                cursor.close();
                return;
            }

            int statusCol = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS);
            int status = (statusCol >= 0) ? cursor.getInt(statusCol) : -1;
            cursor.close();

            Log.d(TAG, "APK 다운로드 상태: " + status);

            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                Log.e(TAG, "APK 다운로드 실패 status=" + status);
                // WebView에 실패 알림
                getBridge().getWebView().post(() ->
                    getBridge().getWebView().evaluateJavascript(
                        "if(window.onApkDownloadFailed) window.onApkDownloadFailed();", null)
                );
                return;
            }

            File apkFile = new File(
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "safetynote-update.apk"
            );

            if (!apkFile.exists()) {
                Log.e(TAG, "APK 파일 없음: " + apkFile.getAbsolutePath());
                getBridge().getWebView().post(() ->
                    getBridge().getWebView().evaluateJavascript(
                        "if(window.onApkDownloadFailed) window.onApkDownloadFailed();", null)
                );
                return;
            }

            Log.d(TAG, "APK 파일 확인: " + apkFile.getAbsolutePath()
                + " (" + apkFile.length() + " bytes)");

            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Android 7.0+ : FileProvider 사용
                // AndroidManifest.xml provider authority = ${applicationId}.fileprovider
                // res/xml/file_paths.xml 에 external-files-path 정의 필수
                Uri apkUri = FileProvider.getUriForFile(
                    MainActivity.this,
                    getPackageName() + ".fileprovider",
                    apkFile
                );
                installIntent.setDataAndType(apkUri,
                    "application/vnd.android.package-archive");
                installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Log.d(TAG, "FileProvider URI: " + apkUri.toString());
            } else {
                // Android 6.0 이하 : 직접 file URI
                installIntent.setDataAndType(
                    Uri.fromFile(apkFile),
                    "application/vnd.android.package-archive"
                );
            }

            startActivity(installIntent);
            Log.d(TAG, "APK 설치 인텐트 실행 완료");

        } catch (Exception e) {
            Log.e(TAG, "APK 설치 실패: " + e.getMessage(), e);
            getBridge().getWebView().post(() ->
                getBridge().getWebView().evaluateJavascript(
                    "if(window.onApkDownloadFailed) window.onApkDownloadFailed();", null)
            );
        }
    }

    // ── FCM 알림 탭 처리: 앱 실행 중 알림 탭 ─────────────────────────────────
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // 앱 실행 중 탭: pendingFcmIntent에 저장 → onResume에서 처리
        if (intent != null && intent.getStringExtra("fcm_type") != null) {
            pendingFcmIntent = intent;
            Log.d(TAG, "onNewIntent: FCM Intent 저장 (onResume에서 처리 예정) type=" + intent.getStringExtra("fcm_type"));
        }
    }

    // ── onResume: pendingFcmIntent 처리 ───────────────────────────────────────
    // onCreate(앱 종료 상태 탭) / onNewIntent(실행 중 탭) 모두 여기서 최종 처리.
    // onResume 시점에는 Capacitor Bridge + WebView가 반드시 준비된 상태.
    // ⚠️ BridgeActivity.onResume()이 public이므로 반드시 public으로 선언해야 함.
    @Override
    public void onResume() {
        super.onResume();
        if (pendingFcmIntent != null) {
            final Intent fcmIntent = pendingFcmIntent;
            pendingFcmIntent = null;  // 중복 처리 방지
            final String type    = fcmIntent.getStringExtra("fcm_type");
            final String refType = fcmIntent.getStringExtra("fcm_ref_type");
            final String refId   = fcmIntent.getStringExtra("fcm_ref_id");
            Log.d(TAG, "onResume: FCM 처리 시작 type=" + type + " ref_type=" + refType + " ref_id=" + refId);
            if (type != null && !type.isEmpty()) {
                // WebView가 준비됐어도 JS 앱이 완전히 로드되기까지 약간 대기
                getBridge().getWebView().postDelayed(new Runnable() {
                    @Override public void run() {
                        executeNavigateJs(type, refType, refId);
                    }
                }, 1000);
            }
        }
    }

    /**
     * WebView에서 _navigateByNotif JS 함수 실행
     *
     * Intent Extra:
     *   fcm_type     — 알림 유형 (task_status, sign_request, tbm_completed 등)
     *   fcm_ref_type — 참조 대상 유형 (task, tbm, education 등)
     *   fcm_ref_id   — 참조 대상 ID
     */
    private void executeNavigateJs(String type, String refType, String refId) {
        try {
            // JS 인젝션 방지: 영문자/숫자/_ 외 문자 제거
            final String safeType    = (type    != null ? type    : "").replaceAll("[^a-zA-Z0-9_]", "");
            final String safeRefType = (refType != null ? refType : "").replaceAll("[^a-zA-Z0-9_]", "");
            final String safeRefId   = (refId   != null ? refId   : "").replaceAll("[^a-zA-Z0-9_\\-]", "");

            final String js = "if(window._navigateByNotif){"
                + "window._navigateByNotif({"
                + "type:'" + safeType + "',"
                + "ref_type:'" + safeRefType + "',"
                + "ref_id:'" + safeRefId + "'"
                + "});"
                + "}";

            Log.d(TAG, "executeNavigateJs: " + js);
            getBridge().getWebView().evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.e(TAG, "executeNavigateJs 오류: " + e.getMessage());
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (downloadReceiver != null) {
            try { unregisterReceiver(downloadReceiver); } catch (Exception ignored) {}
        }
    }

    // ── 런타임 권한 요청 ─────────────────────────────────────────────────────

    private void requestMissingPermissions() {
        List<String> missing = new ArrayList<>();
        for (String perm : REQUIRED_PERMISSIONS) {
            if (ContextCompat.checkSelfPermission(this, perm)
                    != PackageManager.PERMISSION_GRANTED) {
                missing.add(perm);
            }
        }
        if (!missing.isEmpty()) {
            ActivityCompat.requestPermissions(
                this,
                missing.toArray(new String[0]),
                PERM_REQUEST_CODE
            );
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != PERM_REQUEST_CODE) return;
        for (int i = 0; i < permissions.length; i++) {
            boolean granted = (grantResults[i] == PackageManager.PERMISSION_GRANTED);
            Log.d(TAG, "권한 결과: " + permissions[i] + " → " + (granted ? "허용" : "거부"));
        }
    }

    // ── JS↔Java 브릿지 내부 클래스 ──────────────────────────────────────────
    //
    // app.js(WebView) → window.SafetyNoteApp.XXX() 호출
    //   → SharedPreferences("SafetyNotePrefs") 읽기/쓰기
    //   → MyFirebaseMessagingService 가 동일 Prefs 에서 JWT + serverUrl 을 읽어
    //     FCM 토큰을 서버에 등록
    //
    // ⚠️  @JavascriptInterface 는 별도 스레드에서 호출될 수 있으므로
    //     UI 조작 없이 SharedPreferences 쓰기만 수행 — 스레드 안전
    private class SafetyNoteAppBridge {

        /**
         * 로그인 성공 시 호출 — JWT 를 SharedPreferences 에 저장
         *
         * JS: window.SafetyNoteApp.saveAuthToken(token)
         *
         * 저장 후 FCM 토큰을 즉시 서버에 등록 시도
         * (onNewToken 이 이미 발생했지만 JWT 없어 생략된 경우를 보완)
         */
        @JavascriptInterface
        public void saveAuthToken(String token) {
            if (token == null || token.isEmpty()) {
                Log.w(TAG, "saveAuthToken: 빈 토큰 — 무시");
                return;
            }
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putString(KEY_JWT, token).apply();
            Log.d(TAG, "saveAuthToken: JWT 저장 완료 (앞 20자: "
                + token.substring(0, Math.min(20, token.length())) + "...)");

            // FCM 토큰 즉시 재등록 시도
            // onNewToken 이 JWT 없이 호출됐을 때를 위한 보완 처리
            com.google.firebase.messaging.FirebaseMessaging.getInstance()
                .getToken()
                .addOnSuccessListener(fcmToken -> {
                    Log.d(TAG, "FCM 토큰 재등록 시도 (로그인 직후)");
                    new Thread(() -> {
                        // MyFirebaseMessagingService 와 동일한 등록 로직 실행
                        triggerFcmRegistration(fcmToken);
                    }).start();
                })
                .addOnFailureListener(e ->
                    Log.w(TAG, "FCM 토큰 가져오기 실패: " + e.getMessage())
                );
        }

        /**
         * 로그아웃 시 호출 — JWT 를 SharedPreferences 에서 삭제
         *
         * JS: window.SafetyNoteApp.clearAuthToken()
         */
        @JavascriptInterface
        public void clearAuthToken() {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().remove(KEY_JWT).apply();
            Log.d(TAG, "clearAuthToken: JWT 삭제 완료");
        }

        /**
         * 서버 URL 저장 — www/index.html 의 doConnect() 에서 호출 (선택적)
         * MyFirebaseMessagingService 가 serverUrl 을 읽어 API 엔드포인트 결정
         *
         * JS: window.SafetyNoteApp.saveServerUrl(url)
         */
        @JavascriptInterface
        public void saveServerUrl(String url) {
            if (url == null || url.isEmpty()) return;
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putString(KEY_SERVER, url).apply();
            Log.d(TAG, "saveServerUrl: " + url);
        }

        /**
         * APK 직접 다운로드 — DownloadManager 로 즉시 처리
         *
         * [BUG-010-2 Fix]
         * window.open(url, '_system') 은 Capacitor 6 에서 shouldOverrideUrlLoading 을
         * 트리거하지 않는 경우가 있음. 특히 apk_url 이 /api/dist/apk/download 처럼
         * .apk 확장자로 끝나지 않는 내부 API 경로이면 URL 감지 조건도 미충족.
         *
         * 해결: JS 에서 window.SafetyNoteApp.downloadApk(url) 직접 호출
         *       → UI 스레드에서 startApkDownload() 실행 (DownloadManager)
         *
         * JS: window.SafetyNoteApp.downloadApk(url)
         */
        @JavascriptInterface
        public void downloadApk(String apkUrl) {
            if (apkUrl == null || apkUrl.isEmpty()) {
                Log.w(TAG, "downloadApk: 빈 URL — 무시");
                return;
            }
            Log.d(TAG, "downloadApk 브릿지 호출: " + apkUrl);
            // @JavascriptInterface 는 백그라운드 스레드 — DownloadManager 는 메인 스레드 필요
            runOnUiThread(() -> startApkDownload(apkUrl));
        }

        /**
         * 첨부파일 외부 앱으로 열기 — JS→Java 직접 브릿지
         *
         * [BUG-014 Fix]
         * window.open(url, '_system') 은 Capacitor 6 에서 shouldOverrideUrlLoading 을
         * 트리거하지 않아 첨부파일 다운로드가 동작하지 않음.
         * → JS 에서 window.SafetyNoteApp.openAttachment(url, fileName) 직접 호출
         * → UI 스레드에서 openAttachmentExternally() 실행 (DownloadManager)
         *
         * JS: window.SafetyNoteApp.openAttachment(absoluteUrl, fileName)
         *
         * @param attachUrl  절대 URL (https://서버/api/attachments/{id}/download?token=...)
         * @param fileName   파일명 (확장자 포함, MIME 감지 및 저장에 사용)
         */
        @JavascriptInterface
        public void openAttachment(String attachUrl, String fileName) {
            if (attachUrl == null || attachUrl.isEmpty()) {
                Log.w(TAG, "openAttachment: 빈 URL — 무시");
                return;
            }
            // fileName 이 null 이면 URL 에서 추출
            final String safeName = (fileName != null && !fileName.isEmpty())
                ? fileName : "attachment";
            Log.d(TAG, "openAttachment 브릿지 호출: url=" + attachUrl + " file=" + safeName);

            // @JavascriptInterface 는 백그라운드 스레드 → 메인 스레드에서 실행
            // openAttachmentExternally() 내부에서 URL/파라미터로 파일명 직접 추출
            runOnUiThread(() -> openAttachmentExternally(attachUrl));
        }

        /**
         * 사진/이미지를 Android 갤러리(MediaStore)에 직접 저장 — JS→Java 직접 브릿지
         *
         * [BUG-179 Fix]
         * downloadApk() 는 APK 전용으로 "Safety NOTE 업데이트" 알림을 띄우고
         * DownloadManager → 갤러리 자동 인식이 보장되지 않음.
         * → 이미지 전용 브릿지: HttpURLConnection 백그라운드 다운로드
         *   + Android 10+ : MediaStore.Images.Media → 갤러리 직접 저장
         *   + Android 9-  : Environment.DIRECTORY_PICTURES + MediaScannerConnection
         *
         * JS: window.SafetyNoteApp.saveImageToGallery(absoluteUrl, fileName)
         *
         * @param imageUrl   절대 URL (https://서버/api/photos/{id}/img?dl=1&token=...)
         * @param fileName   파일명 (확장자 포함, .jpg/.png 권장)
         */
        @JavascriptInterface
        public void saveImageToGallery(String imageUrl, String fileName) {
            if (imageUrl == null || imageUrl.isEmpty()) {
                Log.w(TAG, "saveImageToGallery: 빈 URL — 무시");
                return;
            }
            final String safeName = (fileName != null && !fileName.isEmpty())
                ? fileName : ("photo_" + System.currentTimeMillis() + ".jpg");

            Log.d(TAG, "saveImageToGallery 브릿지 호출: url=" + imageUrl + " file=" + safeName);

            // UI 토스트: 시작 알림
            runOnUiThread(() ->
                Toast.makeText(MainActivity.this,
                    "\"" + safeName + "\" 갤러리에 저장 중...", Toast.LENGTH_SHORT).show()
            );

            // 백그라운드 Thread: 다운로드 → MediaStore 저장
            new Thread(() -> {
                try {
                    // ── NAS URL 변환: https:3443 → http:3444 ────────────────
                    String dlUrl = imageUrl;
                    if (dlUrl.startsWith("https://") &&
                        !dlUrl.contains("github.com") &&
                        !dlUrl.contains("githubusercontent.com")) {
                        dlUrl = "http://" + dlUrl.substring(8);
                        dlUrl = dlUrl.replaceAll(":3443(/|\\?|$)", ":3444$1");
                    }

                    // token 파라미터 추출 (Authorization 헤더용)
                    final String tokenParam = Uri.parse(dlUrl).getQueryParameter("token");

                    Log.d(TAG, "saveImageToGallery 다운로드: " + dlUrl);

                    // ── HttpURLConnection 직접 다운로드 ─────────────────────
                    URL urlObj = new URL(dlUrl);
                    HttpURLConnection conn = (HttpURLConnection) urlObj.openConnection();
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    if (tokenParam != null && !tokenParam.isEmpty()) {
                        conn.setRequestProperty("Authorization", "Bearer " + tokenParam);
                    }
                    conn.connect();

                    int code = conn.getResponseCode();
                    if (code != HttpURLConnection.HTTP_OK) {
                        Log.e(TAG, "saveImageToGallery 다운로드 실패: HTTP " + code);
                        runOnUiThread(() ->
                            Toast.makeText(MainActivity.this,
                                "사진 저장 실패 (HTTP " + code + ")", Toast.LENGTH_LONG).show()
                        );
                        return;
                    }

                    // MIME 타입 결정
                    String ext = "";
                    int dotIdx = safeName.lastIndexOf('.');
                    if (dotIdx >= 0) ext = safeName.substring(dotIdx + 1).toLowerCase();
                    String mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                    if (mimeType == null || mimeType.isEmpty()) mimeType = "image/jpeg";

                    // ── Android 10+ (API 29+): MediaStore 직접 삽입 ─────────
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.Images.Media.DISPLAY_NAME, safeName);
                        values.put(MediaStore.Images.Media.MIME_TYPE, mimeType);
                        values.put(MediaStore.Images.Media.RELATIVE_PATH,
                            Environment.DIRECTORY_PICTURES + "/SafetyNOTE");
                        values.put(MediaStore.Images.Media.IS_PENDING, 1);

                        Uri collection = MediaStore.Images.Media.getContentUri(
                            MediaStore.VOLUME_EXTERNAL_PRIMARY);
                        Uri itemUri = getContentResolver().insert(collection, values);

                        if (itemUri == null) {
                            Log.e(TAG, "saveImageToGallery: MediaStore insert 실패");
                            runOnUiThread(() ->
                                Toast.makeText(MainActivity.this,
                                    "갤러리 저장 실패 (MediaStore)", Toast.LENGTH_LONG).show()
                            );
                            conn.disconnect();
                            return;
                        }

                        try (InputStream in = conn.getInputStream();
                             OutputStream out = getContentResolver().openOutputStream(itemUri)) {
                            byte[] buf = new byte[8192];
                            int len;
                            while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
                        }

                        values.clear();
                        values.put(MediaStore.Images.Media.IS_PENDING, 0);
                        getContentResolver().update(itemUri, values, null, null);

                        Log.d(TAG, "saveImageToGallery 완료 (MediaStore Q+): " + itemUri);

                    } else {
                        // ── Android 9 이하: 파일 저장 후 MediaScanner 실행 ──
                        File picturesDir = new File(
                            Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES), "SafetyNOTE");
                        if (!picturesDir.exists()) picturesDir.mkdirs();

                        File destFile = new File(picturesDir, safeName);
                        try (InputStream in = conn.getInputStream();
                             FileOutputStream out = new FileOutputStream(destFile)) {
                            byte[] buf = new byte[8192];
                            int len;
                            while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
                        }

                        // MediaScanner 실행 → 갤러리 즉시 인식
                        final String finalMime = mimeType;
                        android.media.MediaScannerConnection.scanFile(
                            MainActivity.this,
                            new String[]{ destFile.getAbsolutePath() },
                            new String[]{ finalMime },
                            (path, uri) -> Log.d(TAG, "MediaScanner 완료: " + path)
                        );
                        Log.d(TAG, "saveImageToGallery 완료 (파일+MediaScanner): "
                            + destFile.getAbsolutePath());
                    }

                    conn.disconnect();

                    // ── UI 토스트: 완료 알림 ────────────────────────────────
                    runOnUiThread(() ->
                        Toast.makeText(MainActivity.this,
                            "\"" + safeName + "\" 갤러리에 저장되었습니다.",
                            Toast.LENGTH_SHORT).show()
                    );

                    // ── WebView JS 콜백: 완료 알림 ──────────────────────────
                    getBridge().getWebView().post(() ->
                        getBridge().getWebView().evaluateJavascript(
                            "if(window.toast) window.toast('\"" + safeName
                                + "\" 갤러리에 저장 완료.', 'success');", null)
                    );

                } catch (Exception e) {
                    Log.e(TAG, "saveImageToGallery 오류: " + e.getMessage(), e);
                    runOnUiThread(() ->
                        Toast.makeText(MainActivity.this,
                            "갤러리 저장 오류: " + e.getMessage(), Toast.LENGTH_LONG).show()
                    );
                }
            }).start();
        }
    }

    // ── FCM 토큰 서버 등록 (로그인 직후 보완용) ──────────────────────────────
    //
    // [BUG-010-1 Fix] https → http 폴백 추가:
    //   NAS 자체서명 인증서 환경에서 HttpURLConnection(HTTPS)은 SSL 오류 발생.
    //   AndroidManifest usesCleartextTraffic=true + http 로 변환하여 호출.
    private void triggerFcmRegistration(String fcmToken) {
        try {
            android.content.SharedPreferences prefs =
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String jwt       = prefs.getString(KEY_JWT, null);
            String serverUrl = prefs.getString(KEY_SERVER, null);

            if (jwt == null || jwt.isEmpty()) {
                Log.w(TAG, "triggerFcmRegistration: JWT 없음 — 등록 생략");
                return;
            }
            if (serverUrl == null || serverUrl.isEmpty()) {
                serverUrl = "https://linkmax.myds.me:3443";
            }

            // ✅ [BUG-010-1 Fix v2] 자체서명 인증서 + HTTPS 전용 포트 대응
            // HttpURLConnection 은 WebView 와 달리 SSL 예외를 공유하지 않으므로
            // 자체서명 인증서에서 SSLHandshakeException 발생.
            // NAS 서버는 HTTPS(3443) 포트만 리슨하므로 http://...:3443 은 빈 응답.
            // 해결: https→http 변환 + 포트 3443→3444 (HTTP 전용 내부 포트).
            // AndroidManifest usesCleartextTraffic=true 설정으로 http 허용됨.
            String effectiveUrl = serverUrl;
            if (effectiveUrl.startsWith("https://")) {
                effectiveUrl = "http://" + effectiveUrl.substring(8);
                Log.d(TAG, "FCM 등록: https→http 변환 (자체서명 인증서 대응)");
            }
            // HTTPS 포트(3443) → HTTP 내부 포트(3444) 변환
            effectiveUrl = effectiveUrl.replaceAll(":3443(/|$)", ":3444$1");
            Log.d(TAG, "FCM 등록: 최종 서버 URL = " + effectiveUrl);

            String apiUrl = effectiveUrl.replaceAll("/+$", "") + "/api/push/register";
            Log.d(TAG, "FCM 토큰 등록 API (로그인 후): " + apiUrl);

            org.json.JSONObject body = new org.json.JSONObject();
            body.put("fcm_token", fcmToken);
            byte[] postData = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);

            java.net.URL url = new java.net.URL(apiUrl);
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + jwt);
            conn.setRequestProperty("Content-Length", String.valueOf(postData.length));
            conn.setDoOutput(true);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);

            try (java.io.OutputStream os = conn.getOutputStream()) {
                os.write(postData);
            }

            int code = conn.getResponseCode();
            Log.d(TAG, "FCM 토큰 등록 응답 (로그인 후): HTTP " + code);
            if (code == 200) {
                Log.i(TAG, "✅ FCM 토큰 서버 등록 완료 (로그인 후 즉시)");
            } else {
                Log.w(TAG, "⚠️ FCM 토큰 등록 실패: HTTP " + code);
            }
        } catch (Exception e) {
            Log.e(TAG, "triggerFcmRegistration 오류: " + e.getMessage());
        }
    }
}
