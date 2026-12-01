# Android HttpEngine experiment

React Native chooses one transport per Android networking module when it creates
its first HTTP call. The default client uses HttpEngine on devices with Android
S SDK Extension 7 or newer. ReactAndroid's
library manifest declares the normal `android.permission.ACCESS_NETWORK_STATE`
permission required by the transport. There is no change to React Native's
minimum SDK.

To opt out, add this element inside the app manifest's `<application>`:

```xml
<meta-data
    android:name="com.facebook.react.networking.experimentalHttpEngine"
    android:value="false" />
```

To observe HTTP/3, make repeated requests to an HTTPS server that advertises it via
`Alt-Svc`:

```js
const controller = new AbortController();
const response = await fetch(url, {signal: controller.signal});
const body = await response.text();
```

Check the negotiated protocol on the server. The first request can use HTTP/2
or HTTP/1.1 while the client learns that the server supports HTTP/3.

`NetworkingModule` uses the internal `HttpTransport` contract to create a
cancellable call and consume response headers and a streaming body. OkHttp
and Android HttpEngine implement the contract separately. The existing native
custom-client hooks still configure the OkHttp adapter.

HttpEngine handles HTTPS reads and uploads, including JSON, binary bodies and
FormData. It uses the existing React Native WebView cookie store for requests
with credentials and preserves progress events. Uploads are staged in the app
cache so native reads and redirects can replay the body without buffering it
in memory. The request still uses the existing JavaScript response handling.

React Native chooses OkHttp for unsupported devices, apps that opt out or
remove the permission, engine initialization failures, and apps that configure a
custom client before the first call. Recreate the networking module after
changing this configuration.

HttpEngine follows redirects itself and uses the Android network security policy
for cleartext traffic on each hop. Requests with URL credentials, repeated
headers, or explicit `Accept-Encoding`, `Host`, or `Proxy-Authorization`
fail when HttpEngine is selected. Apps that require those features can opt out
for all requests. A failed request is never sent through the other transport.
WebSockets and image loading are unchanged.
