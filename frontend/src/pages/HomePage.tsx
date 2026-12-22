import { useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import Select from "@/components/common/Select";
import FeedCard from "@/components/cards/FeedCard";
import { avatarFor, coverFor, demoSlug } from "@/components/cards/artwork";
import { ChevronIcon, FlameIcon, GridIcon, HeartIcon, ListIcon, RefreshIcon } from "@/components/icons/Icon";
import { useAuth } from "@/context/AuthContext";
import type { FeedItem } from "@/types/knowpost";
import { popularFirst } from "./discovery";
import { useFeed } from "./useFeed";
import styles from "./HomePage.module.css";

const sortOptions = [
  { value: "", label: "最新发布" },
  { value: "likes", label: "最多点赞" }
];

const topics = [
  { name: "全部", match: /./ },
  { name: "技术", match: /前端|后端|数据库|编程|Java|SQL|HTTP|CSS|Web|缓存|异步|接口|Promise|Fetch/i },
  { name: "人文", match: /阅读|古文|文学|诗|书|写作|古典|博物馆/ },
  { name: "生活", match: /校园|早餐|饮食|厨房|食堂|茶|带饭|菜谱|美食|便当|社团/ },
  { name: "摄影", match: /摄[影视]|拍摄|拍照|光线|镜头|曝光|夜景|构图/ },
  { name: "旅行", match: /出游|旅|步行|散步|山路|行走|海边|游记|园林|地理|步道/ },
  { name: "设计", match: /设计|无障碍|布局|字幕|排版|海报|视觉|交互|响应式/ },
  { name: "数据", match: /数据|统计|中位数|样本|CSV|耗时|性能/i }
];

const editorsPicks = ["chuzhou-pavilion", "coast-blue-hour", "endpaper-map", "mdn-accessible-web"];

function Highlights({ items }: { items: FeedItem[] }) {
  const [index, setIndex] = useState(0);
  const [batch, setBatch] = useState(0);
  const [expanded, setExpanded] = useState(false);
  const featured = editorsPicks.map(slug => items.find(item => demoSlug(item.coverImage) === slug))
    .filter((item): item is FeedItem => Boolean(item));
  const slides = featured.length ? featured : items.filter(item => item.coverImage).slice(0, 4);
  const current = slides[index] ?? slides[0] ?? items[0];
  const avatar = avatarFor(current.authorAvatar ?? current.authorAvator);
  const ranking = [...items].sort(popularFirst);
  const changeSlide = (offset: number) => setIndex((index + offset + slides.length) % slides.length);
  return (
    <div className={styles.highlights}>
      <section className={styles.hero} aria-label="精选文章">
        <Link to={"/post/" + current.id} className={styles.feature}>
          {current.coverImage && <img className={styles.landscape} src={coverFor(current.coverImage)} alt="" />}
          <span className={styles.eyebrow}>{featured.length ? "编辑精选" : "近期发布"}</span>
          <h1>{current.title}</h1>
          <div className={styles.byline}>
            {avatar && <img src={avatar} alt="" />}{current.authorNickname}
            {current.tags?.[0] && <span>{current.tags[0]}</span>}
          </div>
        </Link>
        {slides.length > 1 && <>
          <div className={styles.dots}>
            {slides.map((item, i) => <button key={item.id} aria-label={"切换到" + item.title}
              aria-pressed={i === index} onClick={() => setIndex(i)} />)}
          </div>
          <div className={styles.arrows}>
            <button aria-label="上一篇精选" onClick={() => changeSlide(-1)}><ChevronIcon /></button>
            <button aria-label="下一篇精选" onClick={() => changeSlide(1)}><ChevronIcon /></button>
          </div>
        </>}
      </section>
      <section className={styles.ranking} data-expanded={expanded}>
        <div className={styles.rankingHead}>
          <h2 title="最近 20 篇知文按点赞数排序，点赞相同时按收藏数排序"><FlameIcon />知光热榜</h2>
          {ranking.length > 5 && <button className={styles.shuffle}
            onClick={() => setBatch((batch + 1) % Math.ceil(ranking.length / 5))}>
            <RefreshIcon width={15} height={15} />换一批
          </button>}
          <button className={styles.expand} aria-expanded={expanded} onClick={() => setExpanded(!expanded)}>
            {expanded ? "收起" : "展开"}<ChevronIcon width={16} height={16} />
          </button>
        </div>
        <ol start={batch * 5 + 1}>
          {ranking.slice(batch * 5, batch * 5 + 5).map((item, i) => (
            <li key={item.id}>
              <Link to={"/post/" + item.id}>
                <b>{String(batch * 5 + i + 1).padStart(2, "0")}</b>
                <span>{item.title}</span>
                {item.likeCount != null && (
                  <small aria-label={item.likeCount + " 个赞"}><HeartIcon width={18} height={18} />{item.likeCount}</small>
                )}
              </Link>
            </li>
          ))}
        </ol>
      </section>
    </div>
  );
}

const HomeFeed = () => {
  const [params, setParams] = useSearchParams();
  const topic = topics.find(t => t.name === params.get("topic")) ?? topics[0];
  const list = params.get("view") === "list";
  const popular = params.get("sort") === "likes";
  const { items, loading, hasMore, error, loadMore } = useFeed(true, topic !== topics[0] || popular);
  const change = (key: string, value?: string) => {
    const next = new URLSearchParams(params);
    if (value) next.set(key, value);
    else next.delete(key);
    setParams(next, { replace: true });
  };
  const visible = items.filter(item => topic === topics[0] || topic.match.test([item.title, ...(item.tags ?? [])].join(" ")));
  if (popular) visible.sort(popularFirst);
  const initial = loading && !items.length;
  return (
    <AppLayout>
      {items.length > 0 && <Highlights items={items.slice(0, 20)} />}
      {initial && <div className={styles.highlights} aria-hidden="true">
        <div className={styles.placeholder} /><div className={styles.placeholder} />
      </div>}
      <div className={styles.toolbar}>
        <div className={styles.topics} role="group" aria-label="分类">
          {topics.map(t => (
            <button key={t.name} aria-pressed={topic === t}
              onClick={() => change("topic", t === topics[0] ? undefined : t.name)}>{t.name}</button>
          ))}
        </div>
        <Select label="排序" value={popular ? "likes" : ""} options={sortOptions}
          onChange={value => change("sort", value)} />
        <div className={styles.view}>
          <button aria-label="网格视图" aria-pressed={!list} onClick={() => change("view")}><GridIcon /></button>
          <button aria-label="列表视图" aria-pressed={list} onClick={() => change("view","list")}><ListIcon /></button>
        </div>
      </div>
      {initial && <div className={styles.masonry} aria-hidden="true">
        {[1,2,3,4].map(i => <div key={i} className={styles.placeholder} />)}
      </div>}
      <div className={list ? styles.list : styles.masonry}>
        {visible.map(item => <FeedCard key={item.id} item={item} layout={list ? "horizontal" : "vertical"} />)}
      </div>
      <div className={styles.more}>
        {error && <p role="alert">{error}</p>}
        {loading ? <span role="status">正在载入知文…</span> :
          (hasMore || error) ? <button className="ghost-button" onClick={loadMore}>{error ? "重试" : "加载更多"}</button> :
          !visible.length && <span>该分类暂时没有知文</span>}
      </div>
    </AppLayout>
  );
};

export default function HomePage() {
  const { user } = useAuth();
  return <HomeFeed key={user?.id ?? "guest"} />;
}
