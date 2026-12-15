import { useEffect, useLayoutEffect, useRef, useState, type FormEvent } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import { ArrowRightIcon, ChevronIcon } from "@/components/icons/Icon";
import { useAuth } from "@/context/AuthContext";
import { apiFetch, ApiError } from "@/services/apiClient";
import { checkSearchAnswer, restoreSearchAnswer } from "@/services/searchAssistant";
import { assistantOwner } from "./searchAssistantSession";
import { LightMark, PageIcon } from "./AssistantChat";
import { currentPlan, openPlanSource, parsePlan, preferencesFor, rememberPlan, stepKey,
  type Plan, type PlanResponse, type Track, type Preferences } from "./learningPlan";
import javaCover from "@/assets/covers/java-first-book-loan.jpg";
import cssCover from "@/assets/covers/mdn-grid-tracks.jpg";
import breakfastCover from "@/assets/covers/pocket-breakfast.jpg";
import styles from "./LearningPage.module.css";

const routes = [
  {
    track: "JAVA", query: "Java", subject: "编程入门", cover: javaCover,
    title: "学 Java，先做项目还是练基础？",
    description: "从一本书的借出和归还开始，试试纸笔推演和动手写项目。",
    prompt: "库存 2 本，借 1 本再还 1 本。归还时误减了 1，你能找到出错的那一步吗？",
    options: ["先带我算一遍", "我能找出来"], example: "想多练练条件判断"
  },
  {
    track: "CSS", query: "CSS", subject: "前端开发", cover: cssCover,
    title: "从 Flex 到 Grid，读懂 CSS 布局",
    description: "用一排按钮弄懂 Flex 的主轴，再用 Grid 摆好三张卡片。",
    prompt: "排一行按钮，你用过 Flex 吗？",
    options: ["刚接触布局", "已经会用 Flex"], example: "想让卡片适应小屏幕"
  },
  {
    track: "BREAKFAST", query: "早八早餐", subject: "校园生活", cover: breakfastCover,
    title: "给早八留出一顿早餐的时间",
    description: "对照宿舍做卷饼和食堂排队，把准备、携带和等餐的时间都算进去。",
    prompt: "早八出门前，你更习惯哪一种？",
    options: ["自己带早餐", "去食堂买"], example: "下雨天也想准时到教室"
  }
] as const;
type Route = typeof routes[number];

function Gallery({ owner }: { owner: string | null }) {
  return (
    <section aria-label="精选学习路线">
      <MainHeader headline="学习路线" />
      <div className={styles.routes}>
        {routes.map(route => {
          const to = "/learn?track=" + route.track;
          const search = "/search?q=" + encodeURIComponent(route.query);
          const plan = owner && currentPlan(owner, route.track);
          return (
            <article key={route.track} className={styles.route}>
              <Link to={search} className={styles.overview}>
                <div className={styles.cover}><img src={route.cover} alt="" /></div>
                <div className={styles.content}>
                  <span className={styles.subject}>{route.subject}</span>
                  <h2>{route.title}</h2>
                  <p>{route.description}</p>
                </div>
              </Link>
              <div className={styles.actions}>
                <Link className={styles.arrange} to={owner ? to : "/login"} state={owner ? undefined : { from: to }}>
                  <LightMark />{plan ? "查看我的路线" : "按我的情况安排"}
                </Link>
                <Link className={styles.search} to={search}>搜文章<ArrowRightIcon width={14} height={14} aria-hidden /></Link>
              </div>
            </article>
          );
        })}
      </div>
    </section>
  );
}

type PlanningProps = { route: Route; owner: string; accessToken: string };

function Editor({ route, owner, accessToken, onClose, onPlan, notice }: PlanningProps & {
  onClose: () => void; onPlan: (plan: Plan) => void; notice: string;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const request = useRef<AbortController>();
  const [choices, setChoices] = useState<Preferences>(() => preferencesFor(owner, route.track));
  const [error, setError] = useState(notice);
  const [pending, setPending] = useState(false);

  useEffect(() => {
    const node = dialog.current!;
    node.showModal();
    return () => { request.current?.abort(); node.close(); };
  }, []);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending) return;
    setPending(true);
    setError("");
    const { signal } = request.current = new AbortController();
    const body = { ...choices, goal: choices.goal.trim() };
    try {
      const result = await apiFetch<PlanResponse>("/api/v1/assistant/learning-plan", { method: "POST", body, accessToken, signal });
      if (!signal.aborted) onPlan(parsePlan(owner, body, result));
    } catch (e) {
      if (signal.aborted) return;
      const status = e instanceof ApiError && e.status;
      setError(status === 409 ? "有篇知文暂时读不到，先试试搜文章吧。" :
        status === 429 ? "知光正在忙，请稍后再试。" :
        status === 401 ? "登录已过期，请重新登录。" : "暂时没能安排好，请再试一次。");
      setPending(false);
    }
  }

  const unit = route.track === "BREAKFAST" ? "天" : "晚";
  return (
    <dialog className={styles.dialog} ref={dialog} aria-labelledby="plan-title"
      onCancel={e => { e.preventDefault(); onClose(); }} onClick={e => { if (e.target === e.currentTarget) onClose(); }}>
      <form onSubmit={submit}>
        <div className={styles.dialogHead}>
          <h2 id="plan-title"><LightMark />{route.query} · 学习路线</h2>
          <button type="button" aria-label="关闭" onClick={onClose}>×</button>
        </div>
        <fieldset disabled={pending}>
          <legend>{route.prompt}</legend>
          <div className={styles.choices}>{route.options.map((label, i) =>
            <button type="button" key={label} aria-pressed={choices.advanced === !!i}
              onClick={() => setChoices({ ...choices, advanced: !!i })}>{label}</button>
          )}</div>
        </fieldset>
        <fieldset disabled={pending}>
          <legend>可用时间</legend>
          <div className={styles.choices}>{([1, 2] as const).map(days =>
            <button type="button" key={days} aria-pressed={choices.days === days}
              onClick={() => setChoices({ ...choices, days })}>{days === 1 ? "一" : "两"}{unit} · {days === 2 && "每" + unit} 30 分钟</button>
          )}</div>
        </fieldset>
        <input aria-label="学习目标（选填）" placeholder={"例如，" + route.example + "（选填）"} maxLength={120}
          disabled={pending} value={choices.goal} onChange={e => setChoices({ ...choices, goal: e.target.value })} />
        {error && <p role="alert" className={styles.error}>{error}</p>}
        <button className={styles.submit} type="submit" disabled={pending}>
          <LightMark />{pending ? "正在安排…" : "生成路线"}
        </button>
      </form>
    </dialog>
  );
}

async function refreshPlan(plan: Plan, accessToken: string, signal: AbortSignal) {
  if (await checkSearchAnswer(plan.contextId, accessToken, signal)) return plan;
  // A context expires after 15 minutes. Re-read the sources without generating new advice.
  const sources = new Map(plan.steps.map(({ source }) => [source.postId, source]));
  const result = await restoreSearchAnswer({
    sources: Array.from(sources.values(), ({ postId, version, contentSha256 }) => ({ postId, version, contentSha256 })),
    questions: [plan.preferences.track]
  }, accessToken, signal);
  if (!result.valid || !result.contextId) throw new Error("expired");
  return { ...plan, contextId: result.contextId };
}

function Planner({ route, owner, accessToken }: PlanningProps) {
  const navigate = useNavigate();
  const [plan, setPlan] = useState<Plan>();
  const [checking, setChecking] = useState(() => !!currentPlan(owner, route.track));
  const [editing, setEditing] = useState(false);
  const [notice, setNotice] = useState("");

  useEffect(() => {
    const last = currentPlan(owner, route.track);
    if (!last) return;
    const controller = new AbortController();
    const { signal } = controller;
    const restore = async () => {
      try {
        const verified = await refreshPlan(last, accessToken, signal);
        if (signal.aborted) return;
        rememberPlan(owner, verified);
        setPlan(verified);
      } catch {
        if (signal.aborted) return;
        setNotice("上次的原文未能核对，请重新生成路线。");
      } finally {
        if (!signal.aborted) setChecking(false);
      }
    };
    void restore();
    return () => controller.abort();
  }, [owner, route.track, accessToken]);

  function update(next: Plan) {
    rememberPlan(owner, next);
    setPlan(next);
    setEditing(false);
    setNotice("");
  }
  if (checking) return <p role="status" className={styles.checking}>正在核对原文…</p>;
  return (
    <>
      {plan ? <Itinerary route={route} owner={owner} plan={plan} update={update} edit={() => setEditing(true)} />
        : <Gallery owner={owner} />}
      {(!plan || editing) && <Editor route={route} owner={owner} accessToken={accessToken} notice={notice}
        onClose={() => plan ? setEditing(false) : navigate("/learn", { replace: true })} onPlan={update} />}
    </>
  );
}

function Itinerary({ route, owner, plan, edit, update }: {
  route: Route; owner: string; plan: Plan; edit: () => void; update: (plan: Plan) => void;
}) {
  const navigate = useNavigate();
  const { steps, tips, done, preferences } = plan;
  const unit = route.track === "BREAKFAST" ? "天" : "晚";
  useLayoutEffect(() => { window.scrollTo(0, 0); }, [plan.contextId]);
  return (
    <section className={styles.itinerary} aria-label={route.title}>
      <div className={styles.toolbar}>
        <Link to="/learn" replace><ChevronIcon width={16} height={16} aria-hidden />全部路线</Link>
        <button className={styles.arrange} onClick={edit}><LightMark />调整安排</button>
      </div>
      <div className={styles.heading}>
        <img src={route.cover} alt="" />
        <div><h1>{route.title}</h1>
          <p>{route.options[Number(preferences.advanced)]} · {preferences.days} {unit} · 共 {preferences.days * 30} 分钟</p>
        </div>
        <span role="status">{done.length === steps.length ? "已全部完成" : "已完成 " + done.length + " / " + steps.length}</span>
      </div>
      <progress aria-label="学习进度" value={done.length} max={steps.length} />
      {!tips.length && <p role="status" className={styles.checking}>AI 提示暂不可用，可以先按基础路线练习。</p>}
      {steps.map((step, index) => {
        const key = stepKey(step);
        const complete = done.includes(key);
        return (
          <div key={key} className={styles.step}>
            {steps[index - 1]?.day !== step.day && <h3>第{step.day === 1 ? "一" : "二"}{unit}</h3>}
            <div className={styles.exercise} data-done={complete || undefined}>
              <label className={styles.stepHead}>
                <input type="checkbox" checked={complete} onChange={() =>
                  update({ ...plan, done: complete ? done.filter(item => item !== key) : [...done, key] })} />
                <strong>{step.title}</strong><span>{step.minutes} 分钟</span>
              </label>
              <p>{step.task}</p>
              <p className={styles.check}><b>自测</b>{step.check}</p>
              {tips[index] && <p className={styles.tip}><LightMark /><span>{tips[index]}</span></p>}
              <button type="button" className={styles.citation} title={step.source.title}
                aria-label={"查看原文 · " + step.source.title + " · " + step.source.quote}
                onClick={() => navigate("/post/" + step.source.postId,
                  { state: { studyCitation: openPlanSource(owner, plan, step) } })}>
                <PageIcon /><span>{step.source.quote.replaceAll("`", "")}</span>
                <ChevronIcon width={15} height={15} aria-hidden />
              </button>
            </div>
          </div>
        );
      })}
    </section>
  );
}

export default function LearningPage() {
  const [params] = useSearchParams();
  const { user, tokens, isLoading } = useAuth();
  const owner = assistantOwner(user, tokens?.accessToken);
  const route = routes.find(item => item.track === params.get("track"));
  return (
    <AppLayout>
      {route && owner && tokens && !isLoading
        ? <Planner key={owner + route.track} route={route} owner={owner} accessToken={tokens.accessToken} />
        : <Gallery owner={owner} />}
    </AppLayout>
  );
}
