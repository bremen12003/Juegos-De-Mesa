package PACKAGE_PLACEHOLDER;

import android.os.Build;
import androidx.annotation.NonNull;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Conexion directa entre dos telefonos (Bluetooth / WiFi directo), SIN internet,
// usando "Nearby Connections" de Google. Un telefono publica la mesa (host),
// el otro la busca (join). Despues se mandan textos de un lado a otro.
@CapacitorPlugin(
    name = "Nearby",
    permissions = {
        @Permission(alias = "loc", strings = {"android.permission.ACCESS_COARSE_LOCATION"}),
        @Permission(alias = "fine", strings = {"android.permission.ACCESS_FINE_LOCATION"}),
        @Permission(alias = "bt", strings = {
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT"}),
        @Permission(alias = "wifi", strings = {"android.permission.NEARBY_WIFI_DEVICES"})
    }
)
public class NearbyPlugin extends Plugin {

    private static final String SERVICE = "com.versatilidad.conquian";

    private ConnectionsClient cc;
    private String peer = null;
    private boolean advertising = false, discovering = false;
    private PluginCall pendingConnect = null;
    private final Map<String, String> found = new LinkedHashMap<>();

    private JSObject ok() { JSObject o = new JSObject(); o.put("ok", true); return o; }

    private List<String> missing() {
        List<String> need = new ArrayList<>();
        int sdk = Build.VERSION.SDK_INT;
        if (getPermissionState("loc") != PermissionState.GRANTED) need.add("loc");
        if (sdk >= 31 && getPermissionState("bt") != PermissionState.GRANTED) need.add("bt");
        if (sdk >= 33 && getPermissionState("wifi") != PermissionState.GRANTED) need.add("wifi");
        return need;
    }

    @PluginMethod
    public void start(PluginCall call) {
        List<String> need = missing();
        if (!need.isEmpty()) {
            if (Build.VERSION.SDK_INT <= 31 && getPermissionState("fine") != PermissionState.GRANTED) need.add("fine");
            requestPermissionForAliases(need.toArray(new String[0]), call, "permsDone");
            return;
        }
        go(call);
    }

    @PermissionCallback
    private void permsDone(PluginCall call) {
        if (!missing().isEmpty()) {
            call.reject("Falta el permiso de Bluetooth / dispositivos cercanos. Acéptalo para jugar con otro teléfono.");
            return;
        }
        go(call);
    }

    private boolean already(Exception e, int code) {
        return (e instanceof ApiException) && ((ApiException) e).getStatusCode() == code;
    }

    private void go(final PluginCall call) {
        String mode = call.getString("mode", "host");
        String name = call.getString("name", "x");
        if (cc == null) cc = Nearby.getConnectionsClient(getContext());
        if ("host".equals(mode)) {
            try { cc.stopAdvertising(); } catch (Exception e) { }
            try { cc.stopAllEndpoints(); } catch (Exception e) { }
            peer = null;
            advertising = false;
            AdvertisingOptions o = new AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build();
            cc.startAdvertising(name, SERVICE, connCb, o)
                .addOnSuccessListener(v -> { advertising = true; call.resolve(ok()); })
                .addOnFailureListener(e -> {
                    if (already(e, 8001)) { advertising = true; call.resolve(ok()); }
                    else call.reject("No se pudo publicar la mesa: " + e.getMessage());
                });
        } else {
            if (discovering) { call.resolve(ok()); return; }
            found.clear();
            DiscoveryOptions o = new DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build();
            cc.startDiscovery(SERVICE, discCb, o)
                .addOnSuccessListener(v -> { discovering = true; call.resolve(ok()); })
                .addOnFailureListener(e -> {
                    if (already(e, 8002)) { discovering = true; call.resolve(ok()); }
                    else call.reject("No se pudo buscar mesas: " + e.getMessage());
                });
        }
    }

    @PluginMethod
    public void listFound(PluginCall call) {
        JSArray arr = new JSArray();
        for (Map.Entry<String, String> en : found.entrySet()) {
            JSObject o = new JSObject();
            o.put("id", en.getKey());
            o.put("name", en.getValue());
            arr.put(o);
        }
        JSObject r = new JSObject();
        r.put("list", arr);
        call.resolve(r);
    }

    @PluginMethod
    public void connect(PluginCall call) {
        final String id = call.getString("id");
        if (id == null) { call.reject("Falta la mesa"); return; }
        if (cc == null) cc = Nearby.getConnectionsClient(getContext());
        if (id.equals(peer)) { call.resolve(ok()); return; }
        if (peer != null) { try { cc.stopAllEndpoints(); } catch (Exception e) { } peer = null; }
        pendingConnect = call;
        cc.requestConnection("J", id, connCb)
            .addOnFailureListener(e -> {
                if (already(e, 8003) && id.equals(peer)) {
                    if (pendingConnect != null) { pendingConnect.resolve(ok()); pendingConnect = null; }
                } else if (pendingConnect != null) {
                    pendingConnect.reject("No se pudo conectar: " + e.getMessage());
                    pendingConnect = null;
                }
            });
    }

    @PluginMethod
    public void send(PluginCall call) {
        String d = call.getString("data", "");
        if (peer == null) { call.reject("Sin conexión con el otro teléfono"); return; }
        byte[] b = d.getBytes(StandardCharsets.UTF_8);
        if (b.length > 32000) { call.reject("Mensaje muy grande"); return; }
        cc.sendPayload(peer, Payload.fromBytes(b));
        call.resolve(ok());
    }

    @PluginMethod
    public void stopDiscovery(PluginCall call) {
        if (cc != null && discovering) { try { cc.stopDiscovery(); } catch (Exception e) { } }
        discovering = false;
        found.clear();
        call.resolve(ok());
    }

    @PluginMethod
    public void stopAll(PluginCall call) {
        if (cc != null) {
            try { cc.stopAdvertising(); } catch (Exception e) { }
            try { cc.stopDiscovery(); } catch (Exception e) { }
            try { cc.stopAllEndpoints(); } catch (Exception e) { }
        }
        advertising = false; discovering = false; peer = null; found.clear();
        call.resolve(ok());
    }

    private void link(boolean up, String id) {
        JSObject o = new JSObject();
        o.put("up", up);
        o.put("id", id);
        notifyListeners("link", o);
    }

    private final ConnectionLifecycleCallback connCb = new ConnectionLifecycleCallback() {
        @Override
        public void onConnectionInitiated(@NonNull String id, @NonNull ConnectionInfo info) {
            if (peer != null && !peer.equals(id)) { cc.rejectConnection(id); return; }
            cc.acceptConnection(id, payCb);
        }

        @Override
        public void onConnectionResult(@NonNull String id, @NonNull ConnectionResolution r) {
            if (r.getStatus().isSuccess()) {
                peer = id;
                try { cc.stopAdvertising(); } catch (Exception e) { }
                try { cc.stopDiscovery(); } catch (Exception e) { }
                advertising = false; discovering = false;
                if (pendingConnect != null) { pendingConnect.resolve(ok()); pendingConnect = null; }
                link(true, id);
            } else if (pendingConnect != null) {
                pendingConnect.reject("El otro teléfono no aceptó la conexión");
                pendingConnect = null;
            }
        }

        @Override
        public void onDisconnected(@NonNull String id) {
            if (id.equals(peer)) { peer = null; link(false, id); }
        }
    };

    private final EndpointDiscoveryCallback discCb = new EndpointDiscoveryCallback() {
        @Override
        public void onEndpointFound(@NonNull String id, @NonNull DiscoveredEndpointInfo info) {
            found.put(id, info.getEndpointName());
        }

        @Override
        public void onEndpointLost(@NonNull String id) {
            found.remove(id);
        }
    };

    private final PayloadCallback payCb = new PayloadCallback() {
        @Override
        public void onPayloadReceived(@NonNull String id, @NonNull Payload p) {
            byte[] b = p.asBytes();
            if (b == null) return;
            JSObject o = new JSObject();
            o.put("data", new String(b, StandardCharsets.UTF_8));
            notifyListeners("msg", o);
        }

        @Override
        public void onPayloadTransferUpdate(@NonNull String id, @NonNull PayloadTransferUpdate u) { }
    };
}
