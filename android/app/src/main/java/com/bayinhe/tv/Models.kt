package com.bayinhe.tv

data class Song(
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0,
    val uri: String = "",          // content:// or file path
    val asset: String = "",        // built-in demo asset name
    val pinyin: String = "",       // initials for search
    val img: String = "",          // online cover url
    val source: String = "",       // online platform: kw/wy/tx/kg/mg, empty = local
    val musicInfo: String = ""     // LX musicInfo JSON for online songs
) {
    fun key() = when {
        source.isNotEmpty() -> "online:$source:$id"
        asset.isNotEmpty() -> "asset:$asset"
        else -> uri.ifEmpty { id }
    }
    val isOnline get() = source.isNotEmpty()
}

data class Playlist(val id: String, var name: String, val songKeys: MutableList<String> = mutableListOf())

data class SourceScript(val name: String, var enabled: Boolean, var path: String = "")

object Quotes {
    // 每日名言：毛选 + 其他名人自然混合，按日期轮换
    val list = listOf(
        "星星之火，可以燎原。——《毛泽东选集》",
        "没有调查，没有发言权。——《毛泽东选集》",
        "自己动手，丰衣足食。——《毛泽东选集》",
        "为人民服务。——《毛泽东选集》",
        "一切反动派都是纸老虎。——《毛泽东选集》",
        "谦虚使人进步，骄傲使人落后。——《毛泽东选集》",
        "世上无难事，只要肯登攀。——毛泽东",
        "横眉冷对千夫指，俯首甘为孺子牛。——鲁迅",
        "其实地上本没有路，走的人多了，也便成了路。——鲁迅",
        "学而不思则罔，思而不学则殆。——孔子",
        "三人行，必有我师焉。——孔子",
        "路漫漫其修远兮，吾将上下而求索。——屈原",
        "天行健，君子以自强不息。——《周易》",
        "想象力比知识更重要。——爱因斯坦",
        "我思故我在。——笛卡尔",
        "生活就像一盒巧克力，你永远不知道下一块是什么味道。——《阿甘正传》",
        "不积跬步，无以至千里。——荀子",
        "纸上得来终觉浅，绝知此事要躬行。——陆游",
        "山重水复疑无路，柳暗花明又一村。——陆游",
        "长风破浪会有时，直挂云帆济沧海。——李白",
        "海内存知己，天涯若比邻。——王勃",
        "音乐是人类共同的语言。——朗费罗",
        "没有音乐，生活是一种错误。——尼采",
        "岁月不居，时节如流。——孔融"
    )
    private var picked: String? = null
    /** 每次重新打开应用随机换一条，不与上次重复（同进程内固定） */
    fun launch(store: Store): String {
        picked?.let { return it }
        var idx = (0 until list.size).random()
        if (list.size > 1 && idx == store.lastQuoteIdx) idx = (idx + 1) % list.size
        store.lastQuoteIdx = idx
        return list[idx].also { picked = it }
    }
}

// 常用汉字拼音首字母（覆盖常见歌名/歌手字，搜不到时回退标题包含匹配）
object Pinyin {
    private val map = HashMap<Char, Char>()
    init {
        val groups = mapOf(
            'a' to "爱安阿", 'b' to "不白百北别冰波本边半", 'c' to "成都春次长唱从才草窗",
            'd' to "的邓大到东都对地当道得", 'e' to "二儿", 'f' to "风飞方发分放峰",
            'g' to "光过高歌给跟国告更", 'h' to "海花好后话红华回还欢黄何",
            'j' to "杰江南家见今就经江几", 'k' to "开看空哭", 'l' to "林李刘梁了来里流浪蓝泪离",
            'm' to "梦美没明毛梦", 'n' to "你那年南夜念", 'p' to "平朋飘", 'q' to "起去情青秋千",
            'r' to "人日荣若", 's' to "是时说谁水思三山上生深", 't' to "天他她听同太她",
            'w' to "我为无王望忘万五", 'x' to "薛小想心星下相笑雪许", 'y' to "一月有也雨云夜音样要杨姚",
            'z' to "周张在中之这再最走真"
        )
        for ((k, v) in groups) for (c in v) map[c] = k
    }
    private val icu: android.icu.text.Transliterator? by lazy {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 24)
                android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII")
            else null
        } catch (e: Throwable) { null }
    }
    fun initials(s: String): String {
        // 系统 ICU 汉字转拼音取每音节首字母（江南->jn），覆盖全部汉字；
        // 无 ICU 时回退内置常用字表
        icu?.let { tr ->
            try {
                val latin = tr.transliterate(s).lowercase()
                val out = StringBuilder()
                for (tok in latin.split(Regex("[^a-z0-9]+"))) {
                    if (tok.isNotEmpty()) out.append(tok[0])
                }
                if (out.isNotEmpty()) return out.toString()
            } catch (e: Throwable) { }
        }
        val sb = StringBuilder()
        for (c in s) {
            when {
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' -> sb.append(c.lowercaseChar())
                map.containsKey(c) -> sb.append(map[c])
            }
        }
        return sb.toString()
    }
}
