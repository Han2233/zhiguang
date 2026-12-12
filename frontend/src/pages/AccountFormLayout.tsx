import type { ReactNode } from "react";
import { Brand } from "@/components/layout/Sidebar";
import styles from "./AccountForm.module.css";

type AccountFormLayoutProps = {
  title: string;
  children: ReactNode;
};

const AccountFormLayout = ({ title, children }: AccountFormLayoutProps) => (
  <div className={styles.page}>
    <header className={styles.header}>
      <div className={styles.headerInner}><Brand /></div>
    </header>
    <main className={styles.card}>
      <h1 className={styles.title}>{title}</h1>
      {children}
    </main>
  </div>
);

export default AccountFormLayout;
