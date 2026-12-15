package com.tongji.llm.rag;

import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityAnswer.Source;
import com.tongji.llm.rag.CommunityLibrary.Article;
import com.tongji.llm.rag.CommunityLibrary.SourceChanged;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

enum LearningTrack {
    JAVA, CSS, BREAKFAST;

    private static final String TRACE = "学 Java 先做项目还是先学基础？先做一次借书演练";
    private static final String FOUNDATIONS = "零基础学 Java，我宁愿先练三晚纸笔";
    private static final String PROJECT = "学 Java，我会先写一个借书台";
    private static final String FLEX = "Flex 布局里的主轴与交叉轴";
    private static final String GRID = "CSS 网格怎样定义轨道并摆放网格项";
    private static final String WRAP = "早八早餐怎么带？我给卷饼做了个纸口袋";
    private static final String CANTEEN = "早八早餐，下雨那天我选食堂排队";

    record Step(int day, int minutes, String title, String task, String check, Source source) {}

    private record Exercise(int day, int minutes, String title, String task, String check,
                            String article, String quote) {}

    List<CommunitySource> select(List<CommunitySource> pool, boolean advanced, int days) {
        return exercises(advanced, days).stream().map(Exercise::article).distinct()
                .map(title -> uniqueArticle(pool, CommunitySource::title, title))
                .toList();
    }

    List<Step> plan(List<Article> articles, boolean advanced, int days) {
        return exercises(advanced, days).stream().map(exercise -> {
            Article article = uniqueArticle(articles, candidate -> candidate.row().title(), exercise.article());
            ReadingPassage passage = ReadingPassage.locate(article.body(), exercise.quote());
            if (passage == null) throw new SourceChanged();
            Source source = Source.of(article, passage.text(), passage.line(), passage.line());
            return new Step(exercise.day(), exercise.minutes(), exercise.title(),
                    exercise.task(), exercise.check(), source);
        }).toList();
    }

    private static <T> T uniqueArticle(List<T> candidates, Function<T, String> titleOf, String title) {
        var matches = candidates.stream().filter(candidate -> title.equals(titleOf.apply(candidate)))
                .limit(2).toList();
        if (matches.size() != 1) throw new SourceChanged();
        return matches.getFirst();
    }

    private List<Exercise> exercises(boolean advanced, int days) {
        if (days < 1 || days > 2) throw new IllegalArgumentException("Only one or two study days are supported");
        List<Exercise> steps = new ArrayList<>(4);
        switch (this) {
            case JAVA -> javaExercises(steps, advanced, days);
            case CSS -> cssExercises(steps, advanced, days);
            case BREAKFAST -> breakfastExercises(steps, advanced, days);
        }
        return steps;
    }

    private static void javaExercises(List<Exercise> steps, boolean advanced, int days) {
        steps.add(new Exercise(1, 10, "演一遍借还",
                "从库存 2 开始，借出一本，再归还一本。写下每次操作后的库存。",
                "能指出把归还误写成减一时，结果从哪一步开始出错。",
                TRACE, "初始库存是二，借出一本，再归还一本。"));
        if (advanced) {
            steps.add(new Exercise(1, 20, "写一个借书台",
                    "用一个集合记录已借书号，实现借出与归还。用 B07 连借两次，再归还。",
                    "第二次借出提示已借出，归还后 B07 可以重新借出。",
                    PROJECT, "用一个集合存放已借书号，自己动手写借出和归还。"));
            if (days == 2) steps.add(new Exercise(2, 30, "检查重启结果",
                    "借出一本书后关闭程序再打开。把借阅记录写进文件，再做一次同样的操作。",
                    "重启后仍能查到这本书已借出，并能正常归还。",
                    PROJECT, "能讲清这次错误，再把记录存入文件。"));
        } else {
            steps.add(new Exercise(1, 20, "换一组数复测",
                    "把库存换成 3，按借 2 本、借 2 本、还 1 本的顺序，逐步记下余量。",
                    "能解释为什么第二次借出失败，并说出最终库存。",
                    FOUNDATIONS, "先把每次检查前后的余量写在纸上"));
            if (days == 2) steps.add(new Exercise(2, 30, "运行并对照",
                    "用变量和分支写出昨天的借书判断。换三组库存和借书数，对照纸上的预测。",
                    "说出每组输入走了哪个分支，输出与预测一致。",
                    FOUNDATIONS, "运行后如果猜错，只改一个条件，看哪一行开始和预想分叉。"));
        }
    }

    private static void cssExercises(List<Exercise> steps, boolean advanced, int days) {
        if (advanced) {
            steps.add(new Exercise(1, 10, "画出网格轨道",
                    "画一个两列一行的阅读区，左列固定 160px，右列填满剩余空间。",
                    "能用 160px 和 1fr 对应两列，并解释哪列会随容器变化。",
                    GRID, "你可以使用固定的轨道尺寸创建网格，比如使用像素单位。"));
        } else {
            steps.add(new Exercise(1, 10, "找准两根轴",
                    "把三个按钮放入 Flex 容器，先横排再竖排，标出两种排列的主轴。",
                    "切到纵向时，能预测主轴和交叉轴的方向。",
                    FLEX, "主轴由 `flex-direction` 定义，另一根轴垂直于它。"));
        }
        steps.add(new Exercise(1, 20, "摆好三张卡片",
                advanced ? "写出两列 Grid 阅读区，把第三张卡片放到第二行并横跨两列。"
                        : "把三张卡片放进两列 Grid，对照它们用 Flex 排成一排时的位置。",
                advanced ? "缩窄容器时，右列能收缩，第三张卡片仍占满一行。"
                        : "能指出第三张卡片所在的行和列，并解释两种排法的差别。",
                GRID, "你可以使用行号、行名或者标定一个网格区域来精确定位元素。"));
        if (days == 2) steps.add(new Exercise(2, 30, "适配窄屏",
                "用 Grid 排阅读区，用 Flex 排卡片里的按钮。窄屏时把外层切成一列。",
                "分别在宽屏和窄屏验证卡片顺序，页面没有横向滚动。",
                FLEX, "一个 flexbox 一次只能处理一个维度上的元素布局"));
    }

    private static void breakfastExercises(List<Exercise> steps, boolean advanced, int days) {
        if (advanced) {
            steps.add(new Exercise(1, 15, "算一算排队",
                    "记下从出门到在教室坐下的时间，把排队、付款、步行分开估算。",
                    "能说出晴天和雨天各留几分钟，并找出差距来自哪里。",
                    CANTEEN, "十一分钟比周三多了五分钟，东西和价钱倒都没变。"));
        } else {
            steps.add(new Exercise(1, 15, "试一次自带",
                    "用手边的食材试做一份早餐，记下准备、收拾和带到教室的时间。",
                    "能独立包好带走，并知道前一晚要准备哪些东西。",
                    WRAP, "干料放在饼的下半边，底边折上来，两侧向里收"));
        }
        steps.add(new Exercise(1, 15, "做出早餐选择",
                advanced ? "估算一份自带早餐的准备和收拾时间，对照食堂路线的总耗时。"
                        : "把食堂排队和付款也算进出门时间，对照自带早餐，给早八选一条路线。",
                "两种方案用同一个结束时间比较，并留下迟到时的备用选择。",
                advanced ? WRAP : CANTEEN,
                advanced ? "这个八分钟只计组装和收拾台面，前一晚洗饭盒的时间另算。"
                        : "不同人的早餐路线要比较，得先约好计到“拿到早餐”还是“坐下开吃”。"));
        if (days == 2) steps.add(new Exercise(2, 30, "试一次备用方案",
                "换一个时间紧或排队长的早晨，试一次备用方案，记下到教室的时间。",
                "定下一个可以当场判断的换路线条件，并能解释为什么。",
                CANTEEN, "进门先看队尾，如果过了贴蓝色胶带的第三块地砖，就先去另一侧看看。"));
    }
}
