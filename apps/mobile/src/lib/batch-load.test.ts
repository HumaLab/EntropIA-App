import { describe, expect, it, vi } from "vitest";
import {
  BATCH_DETAIL_CONCURRENCY,
  buildPageCounts,
  fetchBatchDetails,
  mapSettledWithConcurrency,
  selectBatchThumbRelPath,
} from "./batch-load";

describe("mapSettledWithConcurrency", () => {
  it("preserves order and never rejects on per-item failure", async () => {
    const seen: number[] = [];
    const result = await mapSettledWithConcurrency(
      [1, 2, 3],
      2,
      async (n) => {
        seen.push(n);
        if (n === 2) throw new Error("boom");
        return n * 10;
      },
    );
    expect(seen.sort()).toEqual([1, 2, 3]);
    expect(result[0]).toEqual({ status: "fulfilled", value: 10 });
    expect(result[1].status).toBe("rejected");
    expect(result[2]).toEqual({ status: "fulfilled", value: 30 });
  });

  it("stays within the concurrency bound", async () => {
    let inFlight = 0;
    let peak = 0;
    await mapSettledWithConcurrency(Array.from({ length: 9 }, (_, i) => i), 3, async () => {
      inFlight += 1;
      peak = Math.max(peak, inFlight);
      await new Promise((resolve) => setTimeout(resolve, 5));
      inFlight -= 1;
      return 1;
    });
    expect(peak).toBeLessThanOrEqual(3);
  });

  it("exposes a bounded default concurrency", () => {
    expect(BATCH_DETAIL_CONCURRENCY).toBeLessThanOrEqual(4);
    expect(BATCH_DETAIL_CONCURRENCY).toBeGreaterThanOrEqual(1);
  });
});

describe("fetchBatchDetails", () => {
  const photo = { id: "p", itemType: "photo" };
  const doc = { id: "d", itemType: "document" };

  it("fetches once per row and maps failures to null without throwing", async () => {
    // RED P2: loadBatch fanned out getItem per document for counts and
    // again per row for thumbs (2N), with an all-or-nothing Promise.all.
    const fetchDetail = vi.fn(async (id: string) => {
      if (id === "d") throw new Error("gone");
      return { id, pages: [], files: [{ role: "original", relPath: `${id}.jpg` }] };
    });
    const details = await fetchBatchDetails([photo, doc], fetchDetail);
    expect(fetchDetail).toHaveBeenCalledTimes(2);
    expect(details.get("p")).toEqual({
      id: "p",
      pages: [],
      files: [{ role: "original", relPath: "p.jpg" }],
    });
    expect(details.get("d")).toBeNull();
  });
});

describe("buildPageCounts", () => {
  it("reads counts from the shared details and falls back per row", () => {
    const rows = [
      { id: "a", itemType: "document" },
      { id: "b", itemType: "document" },
      { id: "c", itemType: "photo" },
    ];
    const details = new Map([
      ["a", { id: "a", pages: [{ pageId: "p1", files: [] }], files: [] }],
      ["b", null],
    ]);
    expect(buildPageCounts(rows, details, { b: 7 })).toEqual({ a: 1, b: 7 });
  });
});

describe("selectBatchThumbRelPath", () => {
  it("reuses the same detail: edited photo, first document page, null on failure", () => {
    expect(
      selectBatchThumbRelPath({ id: "p", itemType: "photo" }, {
        id: "p",
        pages: [],
        files: [
          { role: "original", relPath: "orig.jpg" },
          { role: "edited", relPath: "edit.jpg" },
        ],
      }),
    ).toBe("edit.jpg");
    expect(
      selectBatchThumbRelPath({ id: "d", itemType: "document" }, {
        id: "d",
        pages: [
          { pageId: "p1", files: [] },
          {
            pageId: "p2",
            files: [{ role: "original", relPath: "p2.jpg" }],
          },
        ],
        files: [],
      }),
    ).toBe("p2.jpg");
    expect(
      selectBatchThumbRelPath({ id: "d", itemType: "document" }, null),
    ).toBeNull();
    expect(
      selectBatchThumbRelPath({ id: "i", itemType: "interview" }, {
        id: "i",
        pages: [],
        files: [{ role: "audio", relPath: "a.m4a" }],
      }),
    ).toBeNull();
  });
});
