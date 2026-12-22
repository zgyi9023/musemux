import { test } from "node:test";
import assert from "node:assert/strict";
import {
  modelsEndpoint, parseModelsResponse, resolveEffectiveModel,
} from "../shared/model-selector";

test("muse never fakes a model", () => {
  const r = resolveEffectiveModel({ kind: "muse", chosen: "gpt-x", configModel: "y" });
  assert.equal(r.model, "默认模型");
  assert.equal(r.selectable, false);
});

test("api chosen wins, config fallback", () => {
  assert.equal(resolveEffectiveModel({ kind: "api", chosen: "a", configModel: "b" }).model, "a");
  assert.equal(resolveEffectiveModel({ kind: "api", chosen: "", configModel: "b" }).model, "b");
});

test("cli placeholder gates selectability", () => {
  const noPh = resolveEffectiveModel({ kind: "cli", chosen: "a", configModel: "cfg", cliArgs: ["run"] });
  assert.equal(noPh.model, "cfg");
  assert.equal(noPh.selectable, false);
  const ph = resolveEffectiveModel({ kind: "cli", chosen: "a", configModel: "cfg", cliArgs: ["--model", "{model}"] });
  assert.equal(ph.model, "a");
  assert.equal(ph.selectable, true);
});

test("models response + endpoint", () => {
  assert.deepEqual(
    parseModelsResponse({ data: [{ id: "b" }, { id: "a" }, { id: "a" }, {}] }),
    ["a", "b"]
  );
  assert.deepEqual(parseModelsResponse(null), []);
  assert.equal(modelsEndpoint("http://h/v1/"), "http://h/v1/models");
  assert.equal(modelsEndpoint("http://h/v1/chat/completions"), "http://h/v1/models");
});
