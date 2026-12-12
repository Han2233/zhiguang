import { useEffect, useRef, useState } from "react";
import type { ReactNode } from "react";
import clsx from "clsx";
import { Link } from "react-router-dom";
import { avatarFor, coverFor } from "./artwork";
import { useAuth } from "@/context/AuthContext";
import { knowpostService } from "@/services/knowpostService";
import type { KnowpostDetailResponse, VisibleScope } from "@/types/knowpost";
import styles from "./CourseCard.module.css";

const renderEmHighlightedText = (text: string): ReactNode => {
  if (!text.includes("<em")) return text;

  const parts: ReactNode[] = [];
  const re = /<em(?:\s[^>]*)?>(.*?)<\/em>/gis;
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  let key = 0;

  while ((match = re.exec(text)) !== null) {
    const start = match.index;
    if (start > lastIndex) parts.push(text.slice(lastIndex, start));
    parts.push(<em key={`em-${key++}`}>{match[1]}</em>);
    lastIndex = start + match[0].length;
  }

  if (lastIndex < text.length) parts.push(text.slice(lastIndex));
  return parts.length ? <>{parts}</> : text;
};

export type CourseCardProps = {
  id: string;
  title: string;
  summary: string;
  tags: string[];
  isTop?: boolean;
  teacher: {
    name: string;
    avatarUrl?: string;
  };
  coverImage?: string;
  layout?: "vertical" | "horizontal";
  footerExtra?: ReactNode;
  to?: string;
  className?: string;
  editable?: boolean;
  onChanged?: (action: "top" | "visibility" | "delete", payload?: unknown) => void;
};

const CourseCard = ({
  id,
  title,
  summary,
  tags,
  isTop,
  teacher,
  coverImage,
  layout = "vertical",
  footerExtra,
  to,
  className,
  editable = false,
  onChanged
}: CourseCardProps) => {
  const { tokens } = useAuth();
  const [menuOpen, setMenuOpen] = useState(false);
  const [detail, setDetail] = useState<KnowpostDetailResponse | null>(null);
  const [menuLoading, setMenuLoading] = useState(false);
  const [menuError, setMenuError] = useState<string | null>(null);
  const buttonRef = useRef<HTMLButtonElement | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);

  const loadDetailIfNeeded = async (id: string) => {
    if (detail || menuLoading) return;
    try {
      setMenuLoading(true);
      const d = await knowpostService.detail(id, tokens?.accessToken ?? undefined);
      setDetail(d);
    } catch (e) {
      const msg = e instanceof Error ? e.message : "加载详情失败";
      setMenuError(msg);
    } finally {
      setMenuLoading(false);
    }
  };

  const toggleMenu = async (id: string) => {
    const next = !menuOpen;
    setMenuOpen(next);
    if (next) {
      await loadDetailIfNeeded(id);
    }
  };

  // 点击卡片其他区域收起菜单
  useEffect(() => {
    if (!menuOpen) return;
    const onDocClick = (e: MouseEvent) => {
      const target = e.target as Node;
      const btn = buttonRef.current;
      const menu = menuRef.current;
      if (menu && menu.contains(target)) return;
      if (btn && btn.contains(target)) return;
      setMenuOpen(false);
    };
    document.addEventListener("mousedown", onDocClick, true);
    return () => document.removeEventListener("mousedown", onDocClick, true);
  }, [menuOpen]);

  const handleSetTop = async (id: string, isTop: boolean) => {
    try {
      if (!tokens?.accessToken) {
        setMenuError("请先登录");
        return;
      }
      setMenuLoading(true);
      await knowpostService.setTop(id, isTop, tokens.accessToken);
      setDetail(prev => prev ? { ...prev, isTop } : prev);
      setMenuOpen(false);
      onChanged?.("top", { isTop });
    } catch (e) {
      const msg = e instanceof Error ? e.message : "设置置顶失败";
      setMenuError(msg);
    } finally {
      setMenuLoading(false);
    }
  };

  const handleSetVisibility = async (id: string, visible: VisibleScope) => {
    try {
      if (!tokens?.accessToken) {
        setMenuError("请先登录");
        return;
      }
      setMenuLoading(true);
      await knowpostService.setVisibility(id, visible, tokens.accessToken);
      setDetail(prev => prev ? { ...prev, visible } : prev);
      setMenuOpen(false);
      onChanged?.("visibility", { visible });
    } catch (e) {
      const msg = e instanceof Error ? e.message : "设置可见性失败";
      setMenuError(msg);
    } finally {
      setMenuLoading(false);
    }
  };

  const handleDelete = async (id: string) => {
    try {
      if (!tokens?.accessToken) {
        setMenuError("请先登录");
        return;
      }
      if (!window.confirm("确认删除这篇知文吗？删除后不可恢复")) return;
      setMenuLoading(true);
      await knowpostService.remove(id, tokens.accessToken);
      setMenuOpen(false);
      onChanged?.("delete");
    } catch (e) {
      const msg = e instanceof Error ? e.message : "删除失败";
      setMenuError(msg);
    } finally {
      setMenuLoading(false);
    }
  };

  const [failedImage, setFailedImage] = useState<string>();
  const cover = coverFor(coverImage);
  const avatar = avatarFor(teacher.avatarUrl);
  const content = (
    <>
      <div className={styles.coverBox}>
        {cover && cover !== failedImage ? (
          <img className={styles.cover} src={cover} alt="" loading="lazy" onError={() => setFailedImage(cover)} />
        ) : <span className={styles.textCover}>{tags[0] || "知光"}</span>}
      </div>
      <h3 className={styles.title}>{renderEmHighlightedText(title)}</h3>
      {summary && <p className={styles.description}>{renderEmHighlightedText(summary)}</p>}
    </>
  );

  return (
    <article className={clsx(styles.card, layout === "horizontal" && styles.horizontal, className)}>
      {(detail?.isTop ?? isTop) ? (
        <div className={styles.topBadge}><span>置顶</span></div>
      ) : null}
      {editable ? (
        <>
          <button ref={buttonRef} type="button" className={styles.menuButton} onClick={() => toggleMenu(id)} aria-haspopup="true" aria-expanded={menuOpen} title="编辑">
            ⋯
          </button>
          {menuOpen ? (
            <div ref={menuRef} className={styles.menuList} role="menu">
              {menuError ? <div style={{ color: "var(--color-danger)", padding: 6 }}>{menuError}</div> : null}
              <button type="button" className={styles.menuItem} onClick={() => handleSetTop(id, !(detail?.isTop))} disabled={menuLoading}>
                {detail?.isTop ? "取消置顶" : "置顶"}
              </button>
              <button type="button" className={styles.menuItem} onClick={() => handleSetVisibility(id, "public")} disabled={menuLoading}>
                设为公开
              </button>
              <button type="button" className={styles.menuItem} onClick={() => handleSetVisibility(id, "private")} disabled={menuLoading}>
                设为私密
              </button>
              <button type="button" className={clsx(styles.menuItem, styles.menuDanger)} onClick={() => handleDelete(id)} disabled={menuLoading}>
                删除
              </button>
            </div>
          ) : null}
        </>
      ) : null}
      {to ? <Link className={styles.link} to={to}>{content}</Link> : content}
      <div className={styles.footer}>
        <div className={styles.teacher}>
          {avatar ? <img src={avatar} className={styles.teacherAvatar} loading="lazy" alt="" />
            : <span className={styles.teacherAvatar}>{teacher.name?.[0] ?? "知"}</span>}
          <span className={styles.teacherName}>{teacher.name}</span>
        </div>
        {footerExtra}
      </div>
    </article>
  );
};

export default CourseCard;
