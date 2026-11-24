/**
 * Tiny hash router for the app shell (T2). No dependency: routes are plain
 * data, `parseHash`/`hashFor` are pure and unit-tested, and `App.svelte`
 * mirrors the hash into Svelte state with a `hashchange` listener.
 */

export type Route =
  | { screen: "batches" }
  | { screen: "batch"; batchId: string }
  | { screen: "document"; itemId: string }
  | { screen: "photo"; itemId: string }
  | { screen: "interview"; itemId: string }
  | { screen: "export"; batchId: string }
  | { screen: "settings" };

const BATCHES: Route = { screen: "batches" };

/** Parse a `location.hash` value into a route; unknown hashes go home. */
export function parseHash(hash: string): Route {
  const path = hash.startsWith("#") ? hash.slice(1) : hash;
  const segments = path.split("/").filter((s) => s.length > 0);
  if (segments.length === 0) return BATCHES;
  const [head, id] = segments;
  switch (head) {
    case "lote":
      return id ? { screen: "batch", batchId: decodeURIComponent(id) } : BATCHES;
    case "documento":
      return id ? { screen: "document", itemId: decodeURIComponent(id) } : BATCHES;
    case "foto":
      return id ? { screen: "photo", itemId: decodeURIComponent(id) } : BATCHES;
    case "entrevista":
      return id ? { screen: "interview", itemId: decodeURIComponent(id) } : BATCHES;
    case "exportar":
      return id ? { screen: "export", batchId: decodeURIComponent(id) } : BATCHES;
    case "ajustes":
      return { screen: "settings" };
    default:
      return BATCHES;
  }
}

/** Build the hash for a route (inverse of `parseHash`). */
export function hashFor(route: Route): string {
  switch (route.screen) {
    case "batches":
      return "#/";
    case "batch":
      return `#/lote/${encodeURIComponent(route.batchId)}`;
    case "document":
      return `#/documento/${encodeURIComponent(route.itemId)}`;
    case "photo":
      return `#/foto/${encodeURIComponent(route.itemId)}`;
    case "interview":
      return `#/entrevista/${encodeURIComponent(route.itemId)}`;
    case "export":
      return `#/exportar/${encodeURIComponent(route.batchId)}`;
    case "settings":
      return "#/ajustes";
  }
}
