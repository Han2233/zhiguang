import ProfileChats from "./ProfileChats";
import { assistantOwner } from "./searchAssistantSession";
import { appendPosts } from "./discovery";
import { useEffect, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import FeedCard from "@/components/cards/FeedCard";
import { avatarFor } from "@/components/cards/artwork";
import RelationCounters from "@/components/common/RelationCounters";
import { ArrowRightIcon } from "@/components/icons/Icon";
import { useAuth } from "@/context/AuthContext";
import { knowpostService } from "@/services/knowpostService";
import type { FeedItem } from "@/types/knowpost";
import readingCover from "@/assets/covers/moon-courtyard-reading.jpg";
import styles from "./ProfilePage.module.css";
import feedStyles from "./HomePage.module.css";

function profileTags(raw?: string) {
  try {
    const tags: unknown = JSON.parse(raw || "[]");
    return Array.isArray(tags) ? tags.filter((tag): tag is string => typeof tag === "string" && !!tag.trim()) : [];
  } catch {
    return [];
  }
}

function PublishedPosts({ token }: { token: string }) {
  const [items, setItems] = useState<FeedItem[]>([]);
  const [request, setRequest] = useState({ page: 1 });
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");

  useEffect(() => {
    let active = true;
    setLoading(true);
    setError("");
    queueMicrotask(async () => {
      if (!active) return;
      try {
        const result = await knowpostService.mine(request.page, 20, token);
        if (!active) return;
        setItems(previous => appendPosts(request.page === 1 ? [] : previous, result.items));
        setHasMore(result.hasMore);
      } catch (reason) {
        if (active) setError(reason instanceof Error ? reason.message : "知文加载失败");
      } finally {
        if (active) setLoading(false);
      }
    });
    return () => { active = false; };
  }, [request, token]);

  return (
    <section className={styles.posts} aria-label="我的知文">
      {items.length > 0 && (
        <div className={feedStyles.masonry}>
          {items.map(item => (
            <FeedCard key={item.id} item={item} editable onChanged={action => {
              if (action === "delete") setItems(previous => previous.filter(post => post.id !== item.id));
              setRequest({ page: 1 });
            }} />
          ))}
        </div>
      )}
      {loading && <p className={styles.status} role="status">正在加载知文…</p>}
      {error && <p className={styles.error} role="alert">{error}</p>}
      {!loading && !error && items.length === 0 && <p className={styles.empty}>还没有发布知文。</p>}
      {!loading && (error || hasMore) && (
        <button className="ghost-button" type="button"
          onClick={() => setRequest({ page: error ? request.page : request.page + 1 })}>
          {error ? "重试" : "加载更多"}
        </button>
      )}
    </section>
  );
}

export default function ProfilePage() {
  const { user, tokens } = useAuth();
  const [params] = useSearchParams();
  const chats = params.get("tab") === "chats";
  const owner = assistantOwner(user, tokens?.accessToken);
  if (!tokens?.accessToken) {
    return (
      <AppLayout header={<MainHeader headline="个人主页" />}>
        <ProfileChats key="guest" owner={null} requested={chats} />
        <section className={styles.guest} aria-labelledby="profile-sign-in">
          <div className={styles.invitation}>
            <h2 id="profile-sign-in">登录后查看你的主页</h2>
            <p>在这里整理已发布的知文，查看关注和粉丝，也可以随时更新个人资料。</p>
            <div className={styles.actions}>
              <Link className={styles.login} to="/login" state={{ from: "/profile" }}>登录 <ArrowRightIcon width={16} height={16} aria-hidden="true" /></Link>
              <Link className={styles.discover} to="/">先逛逛首页</Link>
            </div>
          </div>
          <img className={styles.guestCover} src={readingCover} alt="" />
        </section>
      </AppLayout>
    );
  }
  if (!user) {
    return <AppLayout header={<MainHeader headline="个人主页" />}><p className={styles.status} role="status">正在读取个人资料…</p></AppLayout>;
  }

  const name = user.nickname || user.phone || user.email || "知光用户";
  const tags = profileTags(user.tagJson);
  const avatar = avatarFor(user.avatar);
  return (
    <AppLayout header={<MainHeader headline="个人主页" />}>
      <section className={styles.profile} aria-label="个人资料">
        <div className={styles.avatar}>
          <span aria-hidden="true">{Array.from(name.trim())[0]}</span>
          {avatar && <img key={avatar} src={avatar} alt="" onError={event => { event.currentTarget.hidden = true; }} />}
        </div>
        <div className={styles.details}>
          <h2>{name}</h2>
          {tags.length > 0 && <div className={styles.tags}>{tags.map(tag => <span key={tag}>{tag}</span>)}</div>}
          {user.bio && <p className={styles.bio}>{user.bio}</p>}
        </div>
        <Link className={`ghost-button ${styles.edit}`} to="/profile/edit">编辑资料</Link>
        <div className={styles.relations}><RelationCounters userId={user.id} /></div>
      </section>
      <div className={styles.posts}>
        <div className={styles.postsHeading}>
          <nav aria-label="个人内容" className={styles.tabs}>
            <Link to="/profile" aria-current={chats ? undefined : "page"}>我的知文</Link>
            <Link to="/profile?tab=chats" aria-current={chats ? "page" : undefined}>我的对话</Link>
          </nav>
          {!chats && <Link to="/create" className={styles.write}>写知文 <ArrowRightIcon width={16} height={16} aria-hidden /></Link>}
        </div>
        {chats ? <ProfileChats key={owner} owner={owner} requested /> :
          <PublishedPosts key={user.id} token={tokens.accessToken} />}
      </div>
    </AppLayout>
  );
}
