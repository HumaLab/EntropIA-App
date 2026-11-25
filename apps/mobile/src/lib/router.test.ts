import { describe, expect, it } from "vitest";
import { hashFor, parseHash } from "./router";

describe("parseHash", () => {
  it("defaults to the cover on empty or unknown hashes", () => {
    expect(parseHash("")).toEqual({ screen: "cover" });
    expect(parseHash("#/")).toEqual({ screen: "cover" });
    expect(parseHash("#/no-existe")).toEqual({ screen: "cover" });
  });

  it("parses the batch list at #/lotes", () => {
    expect(parseHash("#/lotes")).toEqual({ screen: "batches" });
  });

  it("parses the batch screen with its id", () => {
    expect(parseHash("#/lote/abc-123")).toEqual({ screen: "batch", batchId: "abc-123" });
  });

  it("parses item placeholders with the item id", () => {
    expect(parseHash("#/documento/it-1")).toEqual({ screen: "document", itemId: "it-1" });
    expect(parseHash("#/foto/it-2")).toEqual({ screen: "photo", itemId: "it-2" });
    expect(parseHash("#/entrevista/it-3")).toEqual({ screen: "interview", itemId: "it-3" });
  });

  it("parses export with the batch id and settings without params", () => {
    expect(parseHash("#/exportar/b-9")).toEqual({ screen: "export", batchId: "b-9" });
    expect(parseHash("#/ajustes")).toEqual({ screen: "settings" });
  });

  it("falls back to the cover when an id segment is missing", () => {
    expect(parseHash("#/lote/")).toEqual({ screen: "cover" });
    expect(parseHash("#/documento/")).toEqual({ screen: "cover" });
  });
});

describe("hashFor", () => {
  it("round-trips every route through parseHash", () => {
    const routes = [
      { screen: "cover" },
      { screen: "batches" },
      { screen: "batch", batchId: "b-1" },
      { screen: "document", itemId: "it-1" },
      { screen: "photo", itemId: "it-2" },
      { screen: "interview", itemId: "it-3" },
      { screen: "export", batchId: "b-1" },
      { screen: "settings" },
    ] as const;
    for (const route of routes) {
      expect(parseHash(hashFor(route))).toEqual(route);
    }
  });
});
