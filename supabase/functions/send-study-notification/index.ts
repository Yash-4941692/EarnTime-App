const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};
const tokenEndpoint = "https://oauth2.googleapis.com/token";
const firebaseMessagingScope = "https://www.googleapis.com/auth/firebase.messaging";
const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

type ServiceAccount = {
  project_id: string;
  client_email: string;
  private_key: string;
};

type PushDevice = {
  device_id: string;
  fcm_token: string;
};

function jsonResponse(status: number, payload: Record<string, unknown>): Response {
  return new Response(JSON.stringify(payload), {
    status,
    headers: { ...corsHeaders, "Content-Type": "application/json" },
  });
}

function base64Url(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");
}

function decodeBase64(value: string): Uint8Array {
  const padded = value + "=".repeat((4 - value.length % 4) % 4);
  return Uint8Array.from(atob(padded), (character) => character.charCodeAt(0));
}

function pemBytes(pem: string): Uint8Array {
  const base64 = pem.replace(/\\n/g, "\n")
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s/g, "");
  return decodeBase64(base64);
}

async function createGoogleAccessToken(account: ServiceAccount): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  const header = base64Url(new TextEncoder().encode(JSON.stringify({ alg: "RS256", typ: "JWT" })));
  const claims = base64Url(new TextEncoder().encode(JSON.stringify({
    iss: account.client_email,
    scope: firebaseMessagingScope,
    aud: tokenEndpoint,
    iat: now,
    exp: now + 3600,
  })));
  const unsignedAssertion = `${header}.${claims}`;
  const signingKey = await crypto.subtle.importKey(
    "pkcs8",
    pemBytes(account.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    signingKey,
    new TextEncoder().encode(unsignedAssertion),
  );
  const assertion = `${unsignedAssertion}.${base64Url(new Uint8Array(signature))}`;
  const response = await fetch(tokenEndpoint, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });
  const result = await response.json().catch(() => ({}));
  if (!response.ok || typeof result.access_token !== "string") {
    throw new Error("Google service-account authentication failed.");
  }
  return result.access_token;
}

function isUnregisteredToken(payload: any): boolean {
  const details = payload?.error?.details;
  return Array.isArray(details) && details.some((detail: any) =>
    detail?.["@type"] === "type.googleapis.com/google.firebase.fcm.v1.FcmError"
      && detail?.errorCode === "UNREGISTERED"
  );
}

Deno.serve(async (request: Request): Promise<Response> => {
  if (request.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (request.method !== "POST") return jsonResponse(405, { error: "POST required" });

  const supabaseUrl = Deno.env.get("SUPABASE_URL") ?? "";
  const anonKey = Deno.env.get("SUPABASE_ANON_KEY") ?? Deno.env.get("SUPABASE_PUBLISHABLE_KEY") ?? "";
  const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
  const authorization = request.headers.get("Authorization") ?? "";
  if (!supabaseUrl || !anonKey || !serviceRoleKey || !authorization.startsWith("Bearer ")) {
    return jsonResponse(503, { error: "Study notification service is not configured." });
  }

  // Verify the caller's signed-in account before using the server-only key.
  const authResponse = await fetch(`${supabaseUrl.replace(/\/$/, "")}/auth/v1/user`, {
    headers: { apikey: anonKey, Authorization: authorization },
  }).catch(() => null);
  if (!authResponse?.ok) return jsonResponse(401, { error: "Sign in required." });
  const caller = await authResponse.json().catch(() => null);
  const callerId = typeof caller?.id === "string" ? caller.id : "";
  if (!uuidPattern.test(callerId)) return jsonResponse(401, { error: "Sign in required." });

  let body: { invite_id?: unknown };
  try {
    body = await request.json();
  } catch {
    return jsonResponse(400, { error: "Invalid request body." });
  }
  const inviteId = typeof body.invite_id === "string" ? body.invite_id : "";
  if (!uuidPattern.test(inviteId)) return jsonResponse(400, { error: "Invalid invitation ID." });

  const restUrl = `${supabaseUrl.replace(/\/$/, "")}/rest/v1/`;
  const adminHeaders = {
    apikey: serviceRoleKey,
    Authorization: `Bearer ${serviceRoleKey}`,
    Accept: "application/json",
    "Content-Type": "application/json",
  };
  const readRows = async (path: string): Promise<any[]> => {
    const response = await fetch(restUrl + path, { headers: adminHeaders });
    if (!response.ok) throw new Error("Study notification lookup failed.");
    const rows = await response.json();
    return Array.isArray(rows) ? rows : [];
  };

  try {
    const invitations = await readRows(
      `earntime_study_invites?select=id,group_id,sender_id,recipient_id,message,status,created_at&id=eq.${inviteId}&limit=1`,
    );
    const invitation = invitations[0];
    if (!invitation) return jsonResponse(404, { error: "Study invitation not found." });
    if (invitation.sender_id !== callerId) return jsonResponse(403, { error: "Only the sender can notify this recipient." });
    if (invitation.status !== "pending") return jsonResponse(409, { error: "Study invitation is no longer pending." });
    const createdAt = Date.parse(invitation.created_at);
    if (!Number.isFinite(createdAt) || Date.now() - createdAt > 14 * 24 * 60 * 60 * 1000) {
      return jsonResponse(410, { error: "Study invitation has expired." });
    }

    const [senderMembership, recipientMembership] = await Promise.all([
      readRows(`group_members?select=user_id&group_id=eq.${invitation.group_id}&user_id=eq.${callerId}&limit=1`),
      readRows(`group_members?select=user_id&group_id=eq.${invitation.group_id}&user_id=eq.${invitation.recipient_id}&limit=1`),
    ]);
    if (!senderMembership.length || !recipientMembership.length) {
      return jsonResponse(403, { error: "Both people must still belong to the study group." });
    }

    const devices = await readRows(
      `earntime_study_push_devices?select=device_id,fcm_token&user_id=eq.${invitation.recipient_id}&limit=20`,
    ) as PushDevice[];
    if (!devices.length) {
      return jsonResponse(200, { sent: 0, reason: "recipient_has_no_registered_devices" });
    }

    const serviceAccountJson = Deno.env.get("FCM_SERVICE_ACCOUNT_JSON") ?? "";
    if (!serviceAccountJson) {
      return jsonResponse(503, { error: "FCM service-account secret is missing." });
    }
    let serviceAccount: ServiceAccount;
    try {
      serviceAccount = JSON.parse(serviceAccountJson) as ServiceAccount;
    } catch {
      return jsonResponse(503, { error: "FCM service-account secret is invalid." });
    }
    if (!serviceAccount.project_id || !serviceAccount.client_email || !serviceAccount.private_key) {
      return jsonResponse(503, { error: "FCM service-account secret is incomplete." });
    }
    const expectedProject = Deno.env.get("FCM_PROJECT_ID") ?? "";
    if (expectedProject && expectedProject !== serviceAccount.project_id) {
      return jsonResponse(503, { error: "FCM project configuration does not match." });
    }

    const [groups, profiles] = await Promise.all([
      readRows(`groups?select=name&id=eq.${invitation.group_id}&limit=1`),
      readRows(`profiles?select=display_name&id=eq.${callerId}&limit=1`),
    ]);
    const senderName = String(profiles[0]?.display_name ?? "An EarnTime friend").trim() || "An EarnTime friend";
    const groupName = String(groups[0]?.name ?? "your group").trim() || "your group";
    const oauthToken = await createGoogleAccessToken(serviceAccount);
    const projectId = encodeURIComponent(serviceAccount.project_id);
    const staleDeviceIds: string[] = [];
    let sent = 0;
    let failed = 0;

    await Promise.all(devices.map(async (device) => {
      const response = await fetch(
        `https://fcm.googleapis.com/v1/projects/${projectId}/messages:send`,
        {
          method: "POST",
          headers: {
            Authorization: `Bearer ${oauthToken}`,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({
            message: {
              token: device.fcm_token,
              notification: {
                title: `${senderName} sent a study nudge`,
                body: `Join your friend for a study session in ${groupName}.`,
              },
              data: { type: "study_invite", invite_id: invitation.id },
              android: {
                priority: "HIGH",
                ttl: "1209600s",
                notification: {
                  channel_id: "study_nudges",
                  tag: `study-${invitation.id}`,
                  click_action: "com.earntime.app.OPEN_STUDY_INVITES",
                },
              },
            },
          }),
        },
      ).catch(() => null);
      if (!response) {
        failed++;
        return;
      }
      if (response.ok) {
        sent++;
        return;
      }
      const failure = await response.json().catch(() => ({}));
      if (isUnregisteredToken(failure)) staleDeviceIds.push(device.device_id);
      else failed++;
    }));

    if (staleDeviceIds.length) {
      await Promise.all(staleDeviceIds.map((deviceId) => fetch(
        `${restUrl}earntime_study_push_devices?user_id=eq.${invitation.recipient_id}&device_id=eq.${deviceId}`,
        { method: "DELETE", headers: { ...adminHeaders, Prefer: "return=minimal" } },
      ).catch(() => null)));
    }

    return jsonResponse(200, {
      sent,
      failed,
      reason: sent > 0 ? "push_accepted" : "no_device_accepted_push",
    });
  } catch {
    return jsonResponse(502, { error: "Study notification could not be sent right now." });
  }
});
