import { describe, expect, it } from "vitest";
import {
  areParticipantsDirty,
  isDraftDirty,
  mergeTouchedIntoStored,
  shouldResetDraft,
  touchedFields,
} from "./ficha-draft";

describe("touchedFields", () => {
  it("reports fields whose current value differs from the baseline", () => {
    expect(
      touchedFields({ title: "a", date: "2020" }, { title: "b", date: "2020" }),
    ).toEqual(["title"]);
  });

  it("is empty when nothing changed", () => {
    expect(touchedFields({ title: "a" }, { title: "a" })).toEqual([]);
  });

  it("covers added and removed keys on either side", () => {
    expect(touchedFields({ title: "a" }, { title: "a", date: "x" })).toEqual([
      "date",
    ]);
    expect(touchedFields({ title: "a", date: "x" }, { title: "a" })).toEqual([
      "date",
    ]);
  });
});

describe("isDraftDirty", () => {
  const parts = [{ name: "n", role: "interviewee" }];
  it("is clean when values, participants and confirms are untouched", () => {
    expect(isDraftDirty({ title: "a" }, { title: "a" }, parts, parts, [])).toBe(
      false,
    );
  });

  it("is dirty when a value changed", () => {
    expect(isDraftDirty({ title: "a" }, { title: "b" }, parts, parts, [])).toBe(
      true,
    );
  });

  it("is dirty when participants changed", () => {
    expect(
      isDraftDirty({ title: "a" }, { title: "a" }, parts, [], []),
    ).toBe(true);
  });

  it("is dirty when a confirm is staged", () => {
    expect(
      isDraftDirty({ title: "a" }, { title: "a" }, parts, parts, ["date"]),
    ).toBe(true);
  });
});

describe("areParticipantsDirty", () => {
  it("compares rows by name and role", () => {
    const a = [{ name: "n", role: "interviewee" }];
    expect(areParticipantsDirty(a, a)).toBe(false);
    expect(
      areParticipantsDirty(a, [{ name: "n", role: "interviewer" }]),
    ).toBe(true);
    expect(areParticipantsDirty(a, [])).toBe(true);
    expect(
      areParticipantsDirty(a, [
        { name: "n", role: "interviewee" },
        { name: "m", role: "interviewee" },
      ]),
    ).toBe(true);
  });
});

describe("shouldResetDraft", () => {
  it("resets when the item id changes, even when dirty", () => {
    expect(shouldResetDraft("a", "b", true)).toBe(true);
  });

  it("resets on a revision-only refresh when the form is clean", () => {
    expect(shouldResetDraft("a", "a", false)).toBe(true);
  });

  it("keeps user-typed values on a revision-only refresh when dirty", () => {
    // RED P1: the old $effect reset on every revision bump and wiped
    // the draft while the user was typing.
    expect(shouldResetDraft("a", "a", true)).toBe(false);
  });
});

describe("mergeTouchedIntoStored", () => {
  it("keeps newer stored fields the user did not touch", () => {
    // Another screen saved `title` after this draft opened; the draft
    // only touched `description`, so the save must keep the new title.
    const stored = { title: "new server title", description: "old" };
    const baseline = { title: "old", description: "old" };
    const current = { title: "old", description: "mine" };
    expect(mergeTouchedIntoStored(stored, baseline, current)).toEqual({
      title: "new server title",
      description: "mine",
    });
  });

  it("sends the cleared value when the user emptied a touched field", () => {
    const stored = { title: "t", description: "server" };
    const baseline = { title: "t", description: "old" };
    const current = { title: "t", description: "" };
    expect(mergeTouchedIntoStored(stored, baseline, current)).toEqual({
      title: "t",
      description: "",
    });
  });

  it("preserves a stored subject array when untouched", () => {
    const stored = { title: "t", subject: ["a", "b"] };
    const baseline = { title: "t", subject: "a; b" };
    const current = { title: "t", subject: "a; b" };
    expect(mergeTouchedIntoStored(stored, baseline, current)).toEqual(stored);
  });

  it("overlays a touched subject with the typed string", () => {
    const stored = { title: "t", subject: ["a"] };
    const baseline = { title: "t", subject: "a" };
    const current = { title: "t", subject: "a; c" };
    expect(mergeTouchedIntoStored(stored, baseline, current)).toEqual({
      title: "t",
      subject: "a; c",
    });
  });
});
