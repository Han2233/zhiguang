import { Link } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import { ArrowRightIcon } from "@/components/icons/Icon";
import javaCover from "@/assets/covers/java-first-book-loan.jpg";
import cssCover from "@/assets/covers/mdn-grid-tracks.jpg";
import breakfastCover from "@/assets/covers/pocket-breakfast.jpg";
import styles from "./LearningPage.module.css";

const routes = [
  {
    query: "Java",
    subject: "编程入门",
    title: "学 Java，先写项目还是先练基础？",
    description: "把借书台小项目和三晚纸笔练习放在一起读，再试试借书演练，看看自己卡在哪一步。",
    cover: javaCover
  },
  {
    query: "CSS",
    subject: "前端开发",
    title: "从 Flex 到 Grid，读懂 CSS 布局",
    description: "先用 Flex 的主轴解释一排元素怎样对齐，再用 Grid 的行列描述一张卡片该放在哪里。",
    cover: cssCover
  },
  {
    query: "早八早餐",
    subject: "校园生活",
    title: "给早八留出一顿早餐的时间",
    description: "对照宿舍做卷饼和食堂排队两种做法，把准备、携带和等餐的时间都算进去。",
    cover: breakfastCover
  }
];

export default function LearningPage() {
  return (
    <AppLayout header={<MainHeader headline="学习路线" subtitle="从一个问题出发，读几篇不同做法的知文。" />}>
      <section aria-label="精选学习路线" className={styles.routes}>
        {routes.map(route => (
          <Link key={route.query} to={`/search?q=${encodeURIComponent(route.query)}`} className={styles.route}>
            <div className={styles.cover}><img src={route.cover} alt="" /></div>
            <div className={styles.content}>
              <span className={styles.subject}>{route.subject}</span>
              <h2>{route.title}</h2>
              <p>{route.description}</p>
              <span className={styles.action}>搜索「{route.query}」<ArrowRightIcon width={16} height={16} aria-hidden="true" /></span>
            </div>
          </Link>
        ))}
      </section>
    </AppLayout>
  );
}
