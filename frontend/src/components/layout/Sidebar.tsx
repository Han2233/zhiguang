import { useEffect, useRef, useState } from "react";
import { Link, NavLink, useLocation, useNavigate } from "react-router-dom";
import { CreateIcon, HomeIcon, ProfileIcon, SearchIcon, StudyIcon } from "@/components/icons/Icon";
import AuthStatus from "@/features/auth/AuthStatus";
import styles from "./Sidebar.module.css";

const destinations = [
  { to: "/", label: "首页", Icon: HomeIcon },
  { to: "/search", label: "搜索", Icon: SearchIcon },
  { to: "/create", label: "创作", Icon: CreateIcon },
  { to: "/learn", label: "学习", Icon: StudyIcon },
  { to: "/profile", label: "我的", Icon: ProfileIcon }
];

export const Brand = () => (
  <Link to="/" className={styles.brand} aria-label="知光首页">
    <span className={styles.sun} aria-hidden="true" />知光
  </Link>
);

const Sidebar = () => {
  const location = useLocation();
  const navigate = useNavigate();
  const onSearch = location.pathname === "/search";
  const [query, setQuery] = useState("");
  const input = useRef<HTMLInputElement>(null);

  useEffect(() => {
    const focusSearch = (event: KeyboardEvent) => {
      if (event.key !== "/" || event.metaKey || event.ctrlKey || event.altKey || event.isComposing) return;
      if (event.target instanceof HTMLElement && event.target.closest("input,textarea,select,[role='combobox'],[contenteditable]")) return;
      event.preventDefault();
      if (onSearch) document.querySelector<HTMLInputElement>('input[type="search"]')?.focus();
      else input.current?.focus();
    };
    window.addEventListener("keydown", focusSearch);
    return () => window.removeEventListener("keydown", focusSearch);
  }, [onSearch]);

  return (
    <header className={styles.header}>
      <div className={styles.inner}>
        <Brand />
        <nav aria-label="主导航" className={styles.nav}>
          {destinations.map(({ to, label, Icon }) => (
            <NavLink key={to} end={to === "/"} to={to}
              className={({ isActive }) => isActive ? styles.current : undefined}>
              <Icon aria-hidden="true" />{label}
            </NavLink>
          ))}
        </nav>
        {!onSearch && (
          <form role="search" className={styles.search} onSubmit={event => {
            event.preventDefault();
            const term = query.trim();
            navigate(term ? "/search?" + new URLSearchParams({ q: term }) : "/search");
          }}>
            <button aria-label="搜索" type="submit"><SearchIcon width={21} height={21} /></button>
            <input ref={input} aria-label="搜索知文" placeholder="搜索知文、话题…" type="search"
              value={query} onChange={event => setQuery(event.target.value)} />
            <kbd>/</kbd>
          </form>
        )}
        <div className={styles.actions}>
          <Link className={styles.create} to="/create"><CreateIcon width={20} height={20} />写知文</Link>
          <AuthStatus />
        </div>
      </div>
    </header>
  );
};
export default Sidebar;
