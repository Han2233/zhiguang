import { searchSource, type SearchSource } from "../services/searchAnswerEvents.ts";

export type Track = "JAVA" | "CSS" | "BREAKFAST";
export type Preferences = { track: Track; advanced: boolean; days: 1 | 2; goal: string };
type Step = { day: number; minutes: number; title: string; task: string; check: string; source: SearchSource };
export type PlanResponse = { steps: Step[]; tips: string[]; contextId: string };
export type Plan = PlanResponse & { preferences: Preferences; done: string[] };

const active = new Map<Track, { owner: string; plan: Plan }>();
let reading: { owner: string; ticket: string; contextId: string; source: SearchSource } | undefined;

export function clearOtherPlans(owner: string | null) {
  for (const [track, item] of active) if (item.owner !== owner) active.delete(track);
  if (reading?.owner !== owner) reading = undefined;
}

export function currentPlan(owner: string, track: Track) {
  const item = active.get(track);
  return item?.owner === owner ? item.plan : undefined;
}

export function openPlanSource(owner: string, plan: Plan, step: Step) {
  reading = { owner, ticket: crypto.randomUUID(), contextId: plan.contextId, source: step.source };
  return reading.ticket;
}

export function planCitation(owner: string | null, ticket: unknown, id?: string) {
  if (reading && owner === reading.owner && ticket === reading.ticket && id === reading.source.postId) return reading;
  return null;
}

// Only the choices and completed exercise keys need to survive a reload.
// Goals, source text, model output and per-account access contexts stay in memory.
const storageKey = (owner: string, track: Track) => "zhiguang.learning.1." + owner + "." + track;
export const stepKey = (step: Step) => step.source.version + "/" + step.title;

export function preferencesFor(owner: string, track: Track): Preferences {
  const cached = currentPlan(owner, track);
  if (cached) return cached.preferences;
  const choices = progress(owner, track);
  return { track, advanced: choices?.advanced === true, days: choices?.days === 1 ? 1 : 2, goal: "" };
}

function progress(owner: string, track: Track) {
  try {
    return JSON.parse(localStorage.getItem(storageKey(owner, track)) ?? "null") as
      Pick<Preferences, "days" | "advanced"> & { done: string[] } | null;
  } catch {
    return null;
  }
}

export function rememberPlan(owner: string, plan: Plan) {
  const { track, days, advanced } = plan.preferences;
  active.set(track, { owner, plan });
  try {
    localStorage.setItem(storageKey(owner, track), JSON.stringify({ days, advanced, done: plan.done }));
  } catch { /* A blocked storage area still allows in-tab progress. */ }
}

export function parsePlan(owner: string, preferences: Preferences, response: PlanResponse): Plan {
  const fail = () => { throw new Error("路线没有生成完整，请再试一次。"); };
  const text = (v: unknown) => typeof v === "string" && !!v.trim();
  const { steps, tips, contextId } = response;
  if (!text(contextId) || !Array.isArray(steps) || steps.length !== preferences.days + 1 ||
      !Array.isArray(tips) || (tips.length && tips.length !== steps.length) || !tips.every(v => typeof v === "string")) fail();
  const checked = steps.map((step, index) => {
    if (!step || step.day !== (index < 2 ? 1 : 2) || !Number.isInteger(step.minutes) || step.minutes < 1 ||
        ![step.title, step.task, step.check].every(text)) fail();
    return { ...step, source: searchSource(step.source) };
  });
  if (checked[0].minutes + checked[1].minutes !== 30 || (checked[2] && checked[2].minutes !== 30)) fail();
  const local = progress(owner, preferences.track);
  const last = currentPlan(owner, preferences.track);
  const done = last?.preferences.advanced === preferences.advanced ? last.done :
    local?.advanced === preferences.advanced && Array.isArray(local.done) ? local.done : [];
  return { preferences, contextId, tips, steps: checked, done: checked.map(stepKey).filter(key => done.includes(key)) };
}
