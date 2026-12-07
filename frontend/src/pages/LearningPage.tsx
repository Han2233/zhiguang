import { Link } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import AuthStatus from "@/features/auth/AuthStatus";
import styles from "./LearningPage.module.css";

const LearningPage = () => {
  return (
    <AppLayout
      header={
        <MainHeader
          headline="我的学习"
          subtitle="浏览知文，探索感兴趣的主题"
          rightSlot={<AuthStatus />}
        />
      }
    >
      <div className={styles.emptyCard}>
        <div className={styles.icon}>📚</div>
        <div className={styles.title}>学习记录尚未开放</div>
        <div className={styles.description}>去首页探索优质内容吧</div>
        <Link to="/" className="ghost-button">
          前往首页
        </Link>
      </div>
    </AppLayout>
  );
};

export default LearningPage;
