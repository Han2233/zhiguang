import type { FeedItem } from "@/types/knowpost";
import LikeFavBar from "@/components/common/LikeFavBar";
import CourseCard, { type CourseCardProps } from "./CourseCard";

type Props = Pick<CourseCardProps, "layout" | "editable" | "onChanged"> & { item: FeedItem };

export default function FeedCard({ item, ...options }: Props) {
  return (
    <CourseCard
      {...options}
      id={item.id}
      title={item.title}
      summary={item.description ?? ""}
      tags={item.tags ?? []}
      isTop={item.isTop}
      teacher={{ name: item.authorNickname, avatarUrl: item.authorAvatar ?? item.authorAvator }}
      coverImage={item.coverImage}
      to={"/post/" + item.id}
      footerExtra={item.liked === null || item.faved === null ? null : (
        <LikeFavBar
          entityId={item.id}
          compact
          initialCounts={{ like: item.likeCount ?? 0, fav: item.favoriteCount ?? 0 }}
          initialState={{ liked: item.liked, faved: item.faved }}
        />
      )}
    />
  );
}
