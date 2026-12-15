"""Select full Chinese interest entries from a fixed public Wikimedia text dump."""
import argparse
from collections import Counter
from hashlib import sha256
from io import BytesIO
import json
import re
from urllib.request import Request, urlopen

from build import HOME, clean, reject

ROOT = "https://huggingface.co/datasets/wikimedia/wikipedia"
DATA = "20231101.zh"
SHARDS = (
    (587109027, "853ddf4a138c792ad7386d6de831788f96326c03e1e3349f7a315498392e8b56"),
    (263629009, "038b08e5aae38b5a1671794cee3fa0d4952c0d00fa0890a903d2de3f3fe5f703"),
    (126796358, "ec8f6c0dd1418b8fcd454278fb4f2bc7cd0ce8312f29c80b672533942601338f"),
    (262039932, "4884e4933fa91f46dc9bf711db8be07f368da59b8cfc2e00e895a65a3284cbb1"),
    (256719920, "415a5cd235a359a009c6bd6d488c3d9ee81ed3220b9f33fd04214558bc5150cd"),
    (224856014, "803ae27118b1daf9be4403b57b679b8ce065fbffdfdea0c33c517255c17478df"),
)
TOPICS = {
    "美妆个护": (
        "護膚|护肤|保濕|化妝|化妆|彩妝|彩妆|唇彩|唇膏|口紅|口红(?!树)|香水|洗发|洗髮|沐浴|肥皂|洁面|美容|美甲|粉底|腮紅|眼影|面膜|防曬|防晒|美髮|髮型|发型|"
        "洗面|香氛|香皂|洗手液|牙刷|牙膏|指甲油|髮飾|发饰|洗髮|睫毛|剃鬚|香奈兒|兰蔻|歐萊雅|资生堂|資生堂|丝芙兰|嬌蘭|[美護]髮"
    ),
    "穿搭配饰": (
        "服裝|服装|女装|时装|時裝|穿搭|服飾|服饰|時尚|时尚|男裝|女裝|潮牌|外套|西裝|西装|禮服|礼服|衣服|襯衫|衬衫|羊毛衫|運動服|運動鞋|运动鞋|跑鞋|牛仔|夾克|"
        "洋裝|裙$|靴$|套裝|漢服|汉服|旗袍|婚紗|婚纱|和服|浴衣|毛衣|羽绒服|帽$|高跟鞋|涼鞋|皮鞋|球鞋|拖鞋|絲襪|袜子|皮包|背包|手袋|墨鏡|太陽眼鏡|太阳镜|首飾|"
        "首饰|手錶|手表|腕表|腕錶|耳環|耳环|項鍊|项链|手鍊|手鐲|戒指|珠寶|珠宝|刺繡|絲綢|絲巾|圍巾|優衣庫|無印良品"
    ),
    "宠物陪伴": "宠物|寵物|猫$|貓$|犬$|狗$|倉鼠|仓鼠|天竺鼠|龙猫|龍貓|金魚|金鱼|鸚鵡|鹦鹉|兔$|養貓|飼料|水族箱|水族缸|觀賞魚|養狗|猫砂|貓砂|寵物店|貓咖啡",
    "亲子成长": (
        "親子|亲子|育兒|育儿|學前教育|學齡|幼兒教|幼儿教|家庭教育|儿童教育|兒童教育|學前|兒童文學|儿童文学|家庭關係|父母|父親節|母親節|兒童節|儿童节|育嬰|繪本|绘本|"
        "圖畫書|图画书|童書|親職|親子關係|玩具|布偶|积木|積木|玩偶|娃娃|樂高|乐高|小朋友|嬰兒車|婴儿车|兒歌|童谣|童謠|托兒|啟蒙教育"
    ),
    "家居家装": (
        "家具|家俱|室內設計|室内设计|公寓$|小戶型|民居|住居|住宅$|家居|燈具|台灯|吊燈|廚房|厨房|浴室|客廳|臥室|陽台|阳台|玄關|裝修|装修|收納|收纳|沙发|沙發|"
        "地毯|櫥櫃|衣櫃|餐桌|窗簾|地板|壁紙|牆紙|洗衣|家用電器|家電|冰箱|空調|空调|電風扇|空氣清淨|淨水器|吸塵器|掃地機器|咖啡機|電鍋|洗碗機|照明|電磁爐|烤箱|"
        "烘乾機|热水器|床墊|枕頭|租屋|租房"
    ),
    "园艺花草": (
        "盆栽|盆景|園藝|园艺|多肉植物|插花|花藝|花艺|鮮花|花束|花語|花卉|香草|蘭花|兰花|月季|玫瑰|鬱金香|郁金香|天竺葵|雛菊|雏菊|繡球花|百合花|薰衣草|茉莉|茶花|"
        "木槿|水仙花|向日葵|仙人掌|杜鵑花|植物園|植物园|庭園|庭园|園林|园林|花市|園藝|溫室|觀葉|種植|栽培|園圃|扦插|植物花園$|植物花园$"
    ),
    "手作与工艺": (
        "手工藝|手工艺|編織|编织|織物|纺织|紡織|毛線|陶藝|陶瓷|陶器|瓷器|瓷$|雕刻|木工|木雕|紙藝|剪紙|剪纸|摺紙|折纸|針織|針線|織布|工藝|工艺|縫紉|缝纫|黏土|"
        "皮革|十字繡|拼布|結繩|印染|染織|布藝|織錦|玻璃藝術|漆器|剪贴|黏土|風箏|风筝|版畫|版画|篆刻|書法|书法|文具|鋼筆|钢笔|毛筆|毛笔|手帳|書籤|賀卡|水彩|素描|"
        "插畫|油畫|繪畫|涂鴉"
    ),
    "摄影与数码": (
        "攝影|摄影|相機|相机|照相|鏡頭|镜头|數位相|數碼|数码|影像處理|底片|膠卷|胶片|富士軟片|佳能|尼康|萊卡|微單|單反|單眼|智慧型手機|智能手机|手機$|手机$|"
        "平板電腦|筆記型電腦|耳机|耳機|智慧手錶|音响|音響|揚聲器|顯示器|顯示屏|鍵盤|滑鼠|充電器|隨身聽|电子书|電子書|[Ii][Pp](hone|ad|od)|"
        "MacBook|Galaxy [SANZ]|PlayStation|Switch|Kindle|AirPods|Surface |iMac|GoPro"
    ),
    "运动户外": (
        "瑜伽|瑜珈|健身|健美操|普拉提|游泳|滑雪|滑板|攀岩|登山|潛水|潜水|露營|露营|野營|野营|登山|慢跑|跑步|路跑|徒步|越野跑|跑酷|馬拉松|马拉松|山徑|步道|自行車|"
        "自行车|腳踏車|山地车|公路车|單車|骑行|騎行|健行|划艇|帆船|衝浪|冲浪|溜冰|旱冰|飛盤|飛碟球|體操|健走|皮拉提斯|跳繩|戶外運動|水上運動|球類運動|冰上運動|"
        "排球$|棒球$|篮球$|籃球$|壁球$|桌球$|乒乓球$|羽毛球$|羽球$|攀登|徒步旅行|戶外活動|皮划艇|滑水"
    ),
    "汽车出行": (
        "新能源車|新能源车|汽車|汽车|電動車|电动车|轎車|跑車|房車|機車$|摩托車|摩托车|電動自行車|電動機車|汽油車|混合動力|休旅車|電動巴士|共享單車|共享汽車|自行車道|"
        "充電站|停車場|機動車|駕照|駕駛執照|大眾運輸|豐田|本田|福特|賓士|奧迪|法拉利|馬自達|特斯拉|保時捷|比亞迪|比亚迪|BMW |日產|鈴木|雷諾|沃爾沃|凌志|現代汽車"
    ),
    "校园与职场": (
        "大學生活|校園|校园|大學教育|研究生|大學生|高等教育|留學|留学|出國留學|遠距教學|在家教育|學習法|學習方法|自學|讀書會|語言學習|英語教學|教育學|公開課|線上課|"
        "考研|公務員考試|英語考試|雅思|托福|面試|求職|履歷|簡歷|职业规划|職業規劃|職場|工時|工作時間|自由工作|自由職業|兼職|實習|實習生|假期|辦公室|工作環境|遠距工作|"
        "創業|人力資源|團隊合作|時間管理|工作壓力|溝通|職涯|勞動時間|通勤|在家工作|就業"
    ),
    "情绪与人际": (
        "友誼|人際|社交|情緒|情感|心理學|日常生活|婚姻|婚禮|婚俗|戀愛|爱情$|愛情$|約會|自尊|性格|溝通|情商|幸福感|同理心|社會心理|人格|自我認|同儕|歸屬感|注意力|"
        "專注力|內向|外向|拖延|正念|習慣|靈感|創造力|記憶力|情緒智力|認知偏誤|社交網路|生活方式|極簡主義"
    ),
    "音乐与舞蹈": (
        "舞蹈|芭蕾|街舞|拉丁舞|現代舞|舞曲$|音樂$|音乐$|音樂節$|音乐节$|音樂會$|鋼琴|钢琴|小提琴|吉他|薩克斯|樂器|管弦樂$|音樂劇$|合唱團$|演唱會$|歌劇$|"
        "古典音乐|古典音樂|民謠$|搖滾樂|爵士樂|電音|流行音樂|唱片機|黑膠唱片|唱片行|卡拉OK|卡拉ＯＫ"
    ),
    "展览与城市生活": (
        "美術館$|美术馆$|藝術館$|藝術中心$|博物館$|博物馆$|藝術展$|藝術節$|書店$|書局$|獨立書店|市集$|夜市$|咖啡店$|咖啡館$|咖啡廳$|文創園區$|文化園區$|"
        "歷史街區$|生活圈$|動物園$|植物園$|水族館$|主題樂園$|主题公园$|遊樂園$|休閒農場$|步行街$|露天市場$|都市公园$|森林公園$|書展$|圖書館$"
    ),
    "游戏与动漫": (
        "桌遊|桌上遊戲|角色扮演遊戲|桌面遊戲|棋類|棋$|撲克牌|魔方|拼圖|模型玩具|模型車|模型火車|模型製作|漫畫$|动画片$|動畫電影$|動畫作品|動漫節|同人誌|同人文化|"
        "遊戲機|電子遊戲$|电子游戏$|手機遊戲$|益智遊戲|主機遊戲|音樂遊戲|沙盒遊戲|模擬遊戲|休閒遊戲|寶可夢|動物森友會|遊戲設計"
    ),
    "咖啡与饮食文化": (
        "咖啡|烘焙|手沖|茶道|烏龍茶|紅茶|奶茶|綠茶|普洱茶|茶具|手搖飲|飲料$|豆漿|果汁$|巧克力|冰淇淋|甜點$|甜品$|蛋糕|餅乾$|麵包$|面包$|乳酪|優格|素食$|"
        "飲食文化|早午餐|早餐$|地方小吃|烘培|糕點|甜食|茶館"
    ),
}
MATCH = {k: re.compile(v) for k, v in TOPICS.items()}
DROP = re.compile(r"列表|消歧義|時間線|年表|名錄|沿革|列表|[0-9]{3,4}年|事件$|爭議|爆炸|兇殺|災難|事故|武器|軍事|槍|砲|戰爭|步槍|性虐|死亡|自殺|縱火|暴力|傳染病|疾病|恐怖|病$|治療|色情|成人影片|綁架|空難|謀殺|罷工|犯罪|袭击|襲擊|航班|協會$|車站$|大選|災害|選舉|戰役|聯賽|冠軍|巡迴賽|盃|球隊|決賽|第[一二三四五六七八九十0-9]+(届|屆|季)|運動會|職業棒球|職業足球|職業籃球|奧運|賽事|大獎賽|公路賽|俱樂部|錦標賽|大獎$|公司$|工會$|學校$|^(本田|鈴木|福特|雷諾|日產|豐田)[一-鿿]{2,5}$|\((人物|演員|運動員|選手|歌手|政治人物|電影|電視劇|專輯|故事|單曲|人名|歌曲|姓氏)\)")


# Avoid classifying a movie after a kitchen in its name or a railway as a car.
EXCLUDE = re.compile(
    r"毒|[醫医]|[藥药]|病|癌|腫瘤|症$|手術|手术|傳染|健康|危害|急救|血管|乳房|流產|迷幻|自殘|自残|"
    r"射击|軍|间谍|枪|彈藥|綁架|枪击|政治|監視|破解|校[園园].*案|襲擊|詐騙|诈骗|戰鬥|侵犯|勒索|"
    r"虐待|恐怖|屠杀|威脅|謀殺|殺人|谋杀|霸凌|裸體|自殺|自慰|色情|黄[片色]|成人電影|亂倫|性[玩愛交爱暴欲器博文]|"
    r"強姦|强奸|酒精|禁酒|性書|性侵|暴力|動亂|酗酒|射精|資源回收站|事故|攝影術$|疏失|劫持|"
    r"唱片|政治|襲擊|袭击|军用|軍用|醫療|杀人|風波|祕聞|民運|恐襲|動亂|國防|戰鬥|革命|"
    r"性愛|性侵|欺凌|虐待|裸體|手槍|毒品|自殘|自杀|自殺|性行為|性行为|性交易|"
    r"大學|大学|學院|学院|專科學校|學會$|奖$|獎$|研究所$|中心線$|條約|鐵道|軌道|鐵路|铁路|"
    r"同性婚姻|障礙|障碍|激進|歧視|嫌疑|電影節|賽季|賽程|分站|汽車站|列車|火車|客運|公車|巴士路線|"
    r"運動員|运动员|攝影師|摄影师|體育場|体育场|頒獎|頒獎典禮|大戰|熱靴|战役|戰役|開發區|工業園|"
    r"机车$|機車$|机车车辆|電動車組|动车组|國鐵|地鐵|地铁|列车|汽車旅館|電車$|通勤線|空中通勤|"
    r"絲綢之路|丝绸之路|飛行背包|噴射背包|发射|帳單$|账单$|軟體$|遊戲引擎|学习软件|樂隊|乐队|樂團|樂隊|歌手|"
    r"蜘蛛|蛛屬|甲蟲|蟋蟀|魚屬|[鳥鸟]属|蛾屬|狼蛛|^(?!办公室$|辦公室$).*(办公室|辦公室)|"
    r"科學院|官邸|公營住宅|住宅區|公寓大廈|军事|油页岩|大會$|总会$|總會$|分會$|赛$|大賽$|地區$|專輯|"
    r"公路$|大橋$|線$|站$|村$|縣$|鎮$|鄉$|委員會|博覽會|球場|球场|短期大|小學|中學|高中$|中学|職校"
)
OFF_TOPIC = re.compile(
    r"恐怖襲擊|校園槍擊|槍擊案|性侵犯|色情|謀殺案|大屠殺|殺人案|性虐待|精神障礙|絕症|輕生|性玩具|致癌|惡性腫瘤|傳染病|"
    r"生於|出生於|年出生|政治人物|人名，|可以指|是指以下|可能是指|是一位|足球運動員|是.*?運動員[。，]|"
    r"職業選手|[男女]演員|配音員|是.*?藝人|是.*?單曲|是一首|為.*?發行的.+專輯|是一張.*?專輯|"
    r"年[0-9]+月[0-9]+日[－—~～]|出生于|政治運動|政治运动|戰爭|戰役|軍事|發生在|動車組|電力機車|"
    r"動畫角色|日本漫畫|日本漫画|電視連續劇|电竞选手|男歌手|女歌手|男演员|女演员|人物之一|虛構人物|虛構角色|卡通人物|卡通形象|"
    r"節目主持人|影視演員|導演，|編劇，|導演、|导演、|人像攝影師|兒童文學作家|推理小說家|推理小说家|小説家|"
    r"動畫公司|偶像團體|女團|女子組合|樂團，|演唱的歌曲|[全本外原真]名[为為是]|原名[：:]|曾任|筆名|原名為|艺名|藝名|歷任|原名叫|"
    r"内燃机车|鐵路|铁路|公共屋邨|屋苑|屋邨|住宅區|私人住宅|住宅小區|民意代表|出生地|政治家|歌手，|插畫家|漫畫家|運動員，|政治组织"
)
# Use the introductory sentence for titles which do not describe the subject.
INTRO = {
    "美妆个护": r"彩妝品牌|化妝品|美容品牌|護膚品|美妝品牌|護膚品牌|化妆品|护肤品|香水品牌|洗護用品",
    "穿搭配饰": r"服装品牌|服裝品牌|時裝品牌|時尚品牌|運動品牌|服飾品牌|時裝設計|鞋履品牌|珠寶品牌|手錶品牌|鐘錶品牌|奢侈品品牌|運動服飾",
    "宠物陪伴": r"犬種|貓種|品種犬|寵物犬|觀賞魚|家貓品種|小型犬|獵犬品種",
    "家居家装": r"家用電器|廚房用具|衛浴設備|家居用品|家用电器|室內設計|家具品牌|木製家具|生活用品",
    "园艺花草": r"觀賞植物|觀花植物|多肉植物|園藝植物|观赏植物|觀葉植物|常見的花卉",
    "亲子成长": r"兒童繪本|儿童绘本|兒童圖書|兒童讀物|兒童文學作品|親子教育|啟蒙教育",
    "咖啡与饮食文化": (
        r"糕點|甜點|小吃|甜品|街頭美食|特色美食|傳統美食|傳統食品|特色食品|传统食品|特色菜|著名菜|名菜|特色料理|料理之一|傳統料理|茶葉|茶飲|飲品|甜食|小食|麵食|麵包|"
        r"甜点|糕点|饮品|飲料|咖啡連鎖|糕餅|手搖飲|茶館|餐廳|餐館|連鎖餐飲|速食連鎖|餐饮品牌"
    ),
    "民俗与节庆": r"傳統節日|传统节日|傳統節慶|傳統習俗|傳統民俗|民間習俗|傳統節慶活動|非物質文化遺產|民間藝術|傳統工藝|傳統舞蹈",
    "读书与观影": r"推理小說|奇幻小說|科幻小說|科幻小说|長篇小說|長篇科幻|长篇小说|文學作品集|散文集|動畫電影|動畫長片|剧情片|劇情片|愛情喜劇片|浪漫喜劇|動畫長片|紀錄片|纪录片",
    "运动户外": r"體育運動|戶外運動|健身運動|運動項目|極限運動|登山步道|滑雪場|健行步道",
    "汽车出行": r"電動汽車|轎車|休旅車|量產跑車|小型汽車|摩托車款|混合動力車|緊湊型轎車|乘用車|車型之一",
    "摄影与数码": r"數位相機|數碼相機|智慧型手機|智能手机|智慧手機|平板電腦|單眼相機|可換鏡頭|筆記型電腦|攜帶型遊戲機|數位單眼|平板电脑",
}
INTRO = {name: re.compile(regex) for name, regex in INTRO.items()}


def classify(title, lead):
    if len(title) > 30 or DROP.search(title) or EXCLUDE.search(title) or OFF_TOPIC.search(lead):
        return None
    intro = lead.split("。")[0][:95]
    topic = next((name for name, pattern in INTRO.items() if pattern.search(intro)), None)
    if topic:
        if topic == "摄影与数码" and re.search(r"作業系統|操作系统|手機遊戲|手机游戏|軟體|應用程式|程式語言|应用程序|軟件", intro):
            return None
        if topic == "读书与观影" and re.search(r"作家|小說家|小说家|導演和|导演和|電影製作人|編劇及|節目主持|電影工作者|電影公司|年生|出生|專業人士|傳媒人|获得者|得主|大獎|片單", intro):
            return None
        if topic == "咖啡与饮食文化" and re.search(r"日本漫画|漫畫|電視|连续剧|電視劇|電視節目|遊戲|小說|電台|卡通|電影|小説|人物|餐廳老闆|小吃攤販|總部位於.*?大街|借詞", intro):
            return None
        return topic
    if title.startswith("《") or lead.startswith("《") or re.search(
        r"《|電視台|電視連續劇|動畫作品|軟體公司|輕小說|綜藝|戲劇|樂隊|數碼寶貝|歐美歌手|動畫系列|漫畫角色|動畫影集|演員|電影|电影|電視劇|电视剧|電視節目|綜藝節目|電視動畫|是.*?漫畫|是.*?小說|偶像劇|電影作品|樂團|執導|音樂專輯|虛構角色|小說人物|藝名", intro
    ):
        return None
    name = next((name for name, pattern in MATCH.items() if pattern.search(title)), None)
    if name == "汽车出行" and not re.search(r"車|汽车|駕駛|汽油|引擎|轿车|駕照|停車|电动车|摩托|電動|充電", lead):
        return None
    if name == "宠物陪伴" and not re.search(r"寵物|宠物|品種|品种|動物|动物|犬|貓|猫|狗|鸚鵡|鹦鹉|飼養|倉鼠|兔科|兔屬|金魚|金鱼", lead[len(title):]):
        return None
    if name == "园艺花草" and not re.search(r"花|栽|種植|植物|園林|庭園|园林|公園|園藝|公园|园艺|屬|属", lead[len(title):]):
        return None
    if name == "家居家装" and re.search(r"海拔|地名|古蹟|位在|歷史建築|戲劇|樓盤|舊址|文化資產|古建築", intro):
        return None
    return name


def rows(index):
    import pyarrow.parquet as pq
    size, digest = SHARDS[index]
    source = f"{ROOT}/resolve/main/{DATA}/train-{index:05d}-of-00006.parquet"
    request = Request(source, headers={"User-Agent": "ZhiguangCorpus/1.0 (offline reading research)"})
    with BytesIO() as buf:
        checksum = sha256()
        with urlopen(request, timeout=80) as response:
            while chunk := response.read(1024 * 1024):
                if buf.tell() + len(chunk) > size:
                    raise ValueError("Unexpected archive length")
                checksum.update(chunk)
                buf.write(chunk)
        if buf.tell() != size or checksum.hexdigest() != digest:
            raise ValueError(f"Different Wikimedia snapshot at shard {index} ({buf.tell()} bytes)")
        buf.seek(0)
        for batch in pq.ParquetFile(buf).iter_batches(batch_size=512, use_threads=False):
            yield from batch.to_pylist()


def convert(raw, index):
    title, body = raw["title"], raw["text"]
    if len(body) < 430 or len(body) > 140_000:
        return
    topic = classify(title, body[:120])
    if not topic:
        return
    body = re.split(r"\n(?:參考資料|參考文獻|参考资料|参考文献|外部連結|外部链接|相關條目|参见|參見|外部連接)\s*\n", body, maxsplit=1)[0].strip()
    if len(body) < 400 or len(re.findall("[一-鿿]", body)) < len(body)*.35 or body.count("。") < 5:
        return
    pid = str(raw["id"])
    record = dict(id=f"zhwiki:{pid}", title=title, body=body, url=raw["url"], source="zhwiki-interests",
                  author="中文维基百科贡献者", category=topic, kind="百科条目", version=f"{DATA}-{SHARDS[index][1]}",
                  license="CC BY-SA 4.0", license_url="https://creativecommons.org/licenses/by-sa/4.0/",
                  credits=[dict(author="中文维基百科贡献者", url=f"https://zh.wikipedia.org/w/index.php?curid={pid}&action=history",
                                license="CC BY-SA 4.0", changes="维基媒体正文快照。移除部分文末链接与参考资料，过滤联系方式。")])
    checked = dict(record, group="books")
    clean(checked)
    if not reject(checked):
        return record


def refilter(path):
    with path.open(encoding="utf-8") as records:
        for row in map(json.loads, records):
            topic = classify(row["title"], row["body"][:120])
            if topic:
                yield dict(row, category=topic)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("shards", nargs="+", type=int, choices=range(6))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--refresh", action="store_true")
    mode.add_argument("--refilter", action="store_true", help="Apply stricter topic rules to local candidates only")
    args = parser.parse_args()
    for index in args.shards:
        output = HOME / "input" / f"social_topics{index}.jsonl"
        tmp = output.with_suffix(".tmp")
        output.parent.mkdir(parents=True, exist_ok=True)
        if output.exists() and not args.refresh and not args.refilter:
            print("Reusing", output, flush=True)
            continue
        counts, total = Counter(), 0
        try:
            with tmp.open("w", encoding="utf-8") as out:
                entries = refilter(output) if args.refilter else (convert(raw, index) for raw in rows(index))
                for record in entries:
                    if record:
                        counts[record["category"]] += 1
                        total += len(record["body"])
                        out.write(json.dumps(record, ensure_ascii=False) + "\n")
            if not counts:
                raise ValueError("No articles in this shard")
            tmp.replace(output)
            print(index, sum(counts.values()), total, dict(counts), flush=True)
        finally:
            tmp.unlink(missing_ok=True)
