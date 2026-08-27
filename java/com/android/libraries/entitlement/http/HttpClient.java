/*
 * Copyright (C) 2021 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.libraries.entitlement.http;

import static com.android.libraries.entitlement.ServiceEntitlementException.ERROR_HTTP_STATUS_NOT_SUCCESS;
import static com.android.libraries.entitlement.ServiceEntitlementException.ERROR_MALFORMED_HTTP_RESPONSE;
import static com.android.libraries.entitlement.ServiceEntitlementException.ERROR_SERVER_NOT_CONNECTABLE;
import static com.android.libraries.entitlement.http.HttpConstants.RequestMethod.POST;
import static com.android.libraries.entitlement.http.HttpResponse.HTTP_STATUS_PERMANENT_REDIRECT;
import static com.android.libraries.entitlement.http.HttpResponse.HTTP_STATUS_TEMPORARY_REDIRECT;
import static com.android.libraries.entitlement.http.HttpResponse.HTTP_STATUS_PERMANENT_REDIRECT;
import static com.android.libraries.entitlement.http.HttpResponse.HTTP_STATUS_TEMPORARY_REDIRECT;
import static com.android.libraries.entitlement.utils.DebugUtils.logPii;
import static com.android.libraries.entitlement.utils.StringUtils.nullToEmpty;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import android.net.Network;
import android.net.Uri;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.WorkerThread;

import com.android.libraries.entitlement.ServiceEntitlementException;
import com.android.libraries.entitlement.http.HttpConstants.ContentType;
import com.android.libraries.entitlement.http.HttpConstants.Headers;
import com.android.libraries.entitlement.utils.StreamUtils;
import com.android.libraries.entitlement.utils.UrlConnectionFactory;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Implement the HTTP request method according to TS.43 specification. */
public class HttpClient {
    private static final String TAG = "ServiceEntitlement";
    private static final int MAX_REDIRECT_DEPTH = 5;

    private boolean mSaveHistory;
    private ArrayList<String> mHistory;

    public HttpClient(boolean saveHistory) {
        mSaveHistory = saveHistory;
        mHistory = new ArrayList<>();
    }

    @WorkerThread
    public HttpResponse request(HttpRequest request) throws ServiceEntitlementException {
        return request(request, /* redirectDepth= */ 0);
    }

    private HttpResponse request(HttpRequest request, int redirectDepth)
            throws ServiceEntitlementException {
        if (mSaveHistory) {
            mHistory.add(request.toString());
        }
        logPii("HttpClient.request url: " + request.url());
        HttpURLConnection connection = createConnection(request);
        logPii("HttpClient.request headers (partial): " + connection.getRequestProperties());
        try {
            if (POST.equals(request.requestMethod())) {
                try (OutputStream out = new DataOutputStream(connection.getOutputStream())) {
                    // Android JSON toString() escapes forward-slash with back-slash. It's not
                    // supported by some vendor and not mandatory in JSON spec. Undo escaping.
                    String postData = request.postData().toString().replace("\\/", "/");
                    out.write(postData.getBytes(UTF_8));
                    logPii("HttpClient.request post data: " + postData);
                }
            }
            connection.connect(); // This is to trigger SocketTimeoutException early
            HttpResponse response = getHttpResponse(connection);
            if (response.responseCode() == HTTP_STATUS_TEMPORARY_REDIRECT
                        || response.responseCode() == HTTP_STATUS_PERMANENT_REDIRECT) {
                if (redirectDepth >= MAX_REDIRECT_DEPTH) {
                    throw new ServiceEntitlementException(
                            ERROR_HTTP_STATUS_NOT_SUCCESS,
                            response.responseCode(),
                            "Too many redirects");
                }
                String location = response.location();
                if (TextUtils.isEmpty(location)) {
                    throw new ServiceEntitlementException(
                            ERROR_HTTP_STATUS_NOT_SUCCESS,
                            response.responseCode(),
                            "Redirect location is missing");
                }
                Log.d(TAG, "Received HTTP " + response.responseCode() + " redirect to " + location);
                // Preserve the original request's query parameters when following the redirect.
                String query = Uri.parse(request.url()).getEncodedQuery();
                if (!TextUtils.isEmpty(query)) {
                    location = location + (location.contains("?") ? "&" : "?") + query;
                }
                HttpRequest redirectRequest = request.toBuilder()
                        .setUrl(location).build();
                connection.disconnect();
                return request(redirectRequest, redirectDepth + 1);
            }
            logPii("HttpClient.response : " + response.toShortDebugString());
            if (mSaveHistory) {
                mHistory.add(response.toString());
            }
            return response;
        } catch (IOException ioe) {
            throw new ServiceEntitlementException(
                    ERROR_HTTP_STATUS_NOT_SUCCESS,
                    "Connection error stream: "
                            + StreamUtils.inputStreamToStringSafe(connection.getErrorStream())
                            + " IOException: "
                            + ioe.toString(),
                    ioe);
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Retrieves the history of past HTTP request and responses.
     */
    public List<String> getHistory() {
        return mHistory;
    }

    /**
     * Clears the history of past HTTP request and responses.
     */
    public void clearHistory() {
        mHistory.clear();
    }

    private HttpURLConnection createConnection(HttpRequest request)
            throws ServiceEntitlementException {
        try {
            HttpURLConnection connection;
            URL url = new URL(request.url());
            UrlConnectionFactory urlConnectionFactory = request.urlConnectionFactory();
            Network network = request.network();
            if (network != null) {
                connection = (HttpURLConnection) network.openConnection(url);
            } else if (urlConnectionFactory != null) {
                connection = (HttpURLConnection) urlConnectionFactory.openConnection(url);
            } else {
                connection = (HttpURLConnection) url.openConnection();
            }

            connection.setInstanceFollowRedirects(false);
            // add HTTP headers
            for (Map.Entry<String, List<String>> entry : request.requestProperties().entrySet()) {
                for (String value : entry.getValue()) {
                    connection.addRequestProperty(entry.getKey(), value);
                }
            }

            // set parameters
            connection.setRequestMethod(request.requestMethod());
            connection.setConnectTimeout((int) SECONDS.toMillis(request.timeoutInSec()));
            connection.setReadTimeout((int) SECONDS.toMillis(request.timeoutInSec()));
            if (POST.equals(request.requestMethod())) {
                connection.setDoOutput(true);
            }
            return connection;
        } catch (IOException ioe) {
            throw new ServiceEntitlementException(
                    ERROR_SERVER_NOT_CONNECTABLE, "Configure connection failed!", ioe);
        }
    }

    private static HttpResponse getHttpResponse(HttpURLConnection connection)
            throws ServiceEntitlementException {
        HttpResponse.Builder responseBuilder = HttpResponse.builder();
        responseBuilder.setContentType(getContentType(connection));
        try {
            int responseCode = connection.getResponseCode();
            logPii("HttpClient.response headers: " + connection.getHeaderFields());
            boolean isRedirect = responseCode == HTTP_STATUS_TEMPORARY_REDIRECT
                    || responseCode == HTTP_STATUS_PERMANENT_REDIRECT;
            if (responseCode != HttpURLConnection.HTTP_OK
                    && responseCode != HttpURLConnection.HTTP_MOVED_TEMP
                    && !isRedirect) {
                throw new ServiceEntitlementException(
                        ERROR_HTTP_STATUS_NOT_SUCCESS,
                        responseCode,
                        connection.getHeaderField(Headers.RETRY_AFTER),
                        "Invalid connection response: " + responseCode);
            }
            responseBuilder.setResponseCode(responseCode);
            responseBuilder.setResponseMessage(nullToEmpty(connection.getResponseMessage()));
            responseBuilder.setLocation(
                    nullToEmpty(connection.getHeaderField(Headers.LOCATION)));
        } catch (IOException e) {
            throw new ServiceEntitlementException(
                    ERROR_HTTP_STATUS_NOT_SUCCESS, "Read response code failed!", e);
        }
        responseBuilder.setCookies(getCookies(connection));
        try {
            int responseCode = connection.getResponseCode();
            // {@code CronetHttpURLConnection.getInputStream()} throws if the
            // caller tries to read the response body of a redirect when
            // redirects are disabled.
            boolean isRedirect =
                    responseCode == HTTP_STATUS_TEMPORARY_REDIRECT
                            || responseCode == HTTP_STATUS_PERMANENT_REDIRECT;
            String responseBody =
                    (responseCode == HttpURLConnection.HTTP_MOVED_TEMP || isRedirect)
                    ? ""
                    : readResponse(connection);
            logPii("HttpClient.response body: " + responseBody);
            responseBuilder.setBody(responseBody);
        } catch (IOException e) {
            throw new ServiceEntitlementException(
                    ERROR_MALFORMED_HTTP_RESPONSE, "Read response body/message failed!", e);
        }
        return responseBuilder.build();
    }

    private static String readResponse(URLConnection connection) throws IOException {
        try (InputStream in = connection.getInputStream()) {
            return StreamUtils.inputStreamToStringSafe(in);
        }
    }

    private static int getContentType(URLConnection connection) {
        String contentType = connection.getHeaderField(ContentType.NAME);
        if (TextUtils.isEmpty(contentType)) {
            return ContentType.UNKNOWN;
        }

        if (contentType.contains("xml")) {
            return ContentType.XML;
        } else if ("text/vnd.wap.connectivity".equals(contentType)) {
            // Workaround that a server vendor uses this type for XML
            return ContentType.XML;
        } else if (contentType.contains("json")) {
            return ContentType.JSON;
        }
        return ContentType.UNKNOWN;
    }

    private static List<String> getCookies(URLConnection connection) {
        List<String> cookies = connection.getHeaderFields().get(Headers.SET_COOKIE);
        return cookies == null ? Collections.emptyList() : cookies;
    }
}
