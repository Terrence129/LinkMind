package com.linkmind.voice;

import java.util.ArrayList;
import java.util.List;

// Singapore system voices: https://help.aliyun.com/zh/model-studio/qwen-audio-tts-voice-list
final class VoiceCatalog {
    record Sound(String id, String name, String status, boolean custom, String model,
                 String language, String gender, String sample) {}

    private static final List<Sound> SHARED = multilingualVoices();
    static final List<Sound> BUILTIN = catalog();

    static boolean multilingual(String voice) {
        return SHARED.stream().anyMatch(s -> s.id().equals(voice) || ("plus:"+s.id()).equals(voice));
    }

    private static List<Sound> multilingualVoices() {
        var shared = new ArrayList<Sound>();
        shared.add(flash("longanhuan_v3.1", "安欢", "多语种与方言", "女", "你好，我是你的助手。今天有什么安排？"));
        shared.add(flash("xunanchuan_v3.1", "南川", "多语种与方言", "男", "你好，我是你的助手。今天有什么安排？"));
        shared.add(flash("longanlingxin_v3.1", "灵心", "多语种与方言", "女", "你好，我是你的助手。今天有什么安排？"));
        shared.add(flash("longanfengyue_v3.1", "风悦", "多语种与方言", "女", "你好，我是你的助手。今天有什么安排？"));
        return List.copyOf(shared);
    }

    private static List<Sound> catalog() {
        var sounds = new ArrayList<>(SHARED);
        sounds.add(flash("Emily_v3.1", "Emily", "英语 · 英式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Luna_v3.1", "Luna", "英语 · 英式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Eric_v3.1", "Eric", "英语 · 英式", "男", "Hello, how can I help you today?"));
        sounds.add(flash("Luca_v3.1", "Luca", "英语 · 英式", "男", "Hello, how can I help you today?"));
        sounds.add(flash("Abby_v3.1", "Abby", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Annie_v3.1", "Annie", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Ava_v3.1", "Ava", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Beth_v3.1", "Beth", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Betty_v3.1", "Betty", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Cally_v3.1", "Cally", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Cindy_v3.1", "Cindy", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Donna_v3.1", "Donna", "英语 · 美式", "女", "Hello, how can I help you today?"));
        sounds.add(flash("Andy_v3.1", "Andy", "英语 · 美式", "男", "Hello, how can I help you today?"));
        sounds.add(flash("Brian_v3.1", "Brian", "英语 · 美式", "男", "Hello, how can I help you today?"));
        sounds.add(flash("David_v3.1", "David", "英语 · 美式", "男", "Hello, how can I help you today?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-zora_bg", "Zora", "保加利亚语", "男", "Здравейте, как сте днес?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-linde_nl", "Linde", "荷兰语", "男", "Hallo, hoe gaat het vandaag?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-hajnal_hu", "Hajnal", "匈牙利语", "女", "Szia, hogy vagy ma?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-senin_ro", "Senin", "罗马尼亚语", "男", "Bună, ce mai faci astăzi?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-birk_da", "Birk", "丹麦语", "男", "Hej, hvordan har du det i dag?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-lipa_hr", "Lipa", "克罗地亚语", "男", "Bok, kako si danas?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-avgi_el", "Avgi", "希腊语", "男", "Γεια σου, πώς είσαι σήμερα;"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-jitrenka_cs", "Jitrenka", "捷克语", "男", "Ahoj, jak se dnes máš?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-solglimt_nn", "Solglimt", "挪威语", "男", "Hei, korleis har du det i dag?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-glimma_sv", "Glimma", "瑞典语", "女", "Hej, hur mår du idag?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-svar_hi", "Svar", "印地语", "男", "नमस्ते, आज आप कैसे हैं?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-iskra_sk", "Iskra", "斯洛伐克语", "女", "Ahoj, ako sa dnes máš?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-aava_fi", "Aava", "芬兰语", "男", "Hei, mitä sinulle kuuluu tänään?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-sahar_ur", "Sahar", "乌尔都语", "男", "سلام، آج آپ کیسے ہیں؟"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-jasna_sr", "Jasna", "塞尔维亚语", "男", "Здраво, како си данас?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-brisa_es_mx", "Brisa", "墨西哥西班牙语", "女", "Hola, ¿cómo estás hoy?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-ausra_lt", "Ausra", "立陶宛语", "男", "Labas, kaip šiandien sekasi?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-rasa_lv", "Rasa", "拉脱维亚语", "女", "Sveiki, kā jums šodien klājas?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-deniz_tr", "Deniz", "土耳其语", "男", "Merhaba, bugün nasılsın?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-ava_fa", "Ava", "波斯语", "男", "سلام، امروز چطوری؟"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-or_he", "Or", "希伯来语", "男", "שלום, מה שלומך היום?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-ayalguu_mn", "Ayalguu", "蒙古语", "男", "Сайн байна уу? Өнөөдөр ямар байна?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-zarja_sl", "Zarja", "斯洛文尼亚语", "男", "Živjo, kako si danes?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-ishiq_az", "Ishiq", "阿塞拜疆语", "男", "Salam, bu gün necəsən?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-zorza_pl", "Zorza", "波兰语", "男", "Cześć, jak się dziś masz?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-alba_ca", "Alba", "加泰罗尼亚语", "男", "Hola, com estàs avui?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-romduol_km", "Romduol", "高棉语", "男", "សួស្តី ថ្ងៃនេះអ្នកសុខសប្បាយទេ?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-aurora_pt_br", "Aurora", "巴西葡萄牙语", "男", "Olá, como você está hoje?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-dao_lo", "Dao", "老挝语", "男", "ສະບາຍດີ ມື້ນີ້ເຈົ້າເປັນແນວໃດ?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-tsiskari_ka", "Tsiskari", "格鲁吉亚语", "男", "გამარჯობა, როგორ ხარ დღეს?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-lente_af", "Lente", "南非荷兰语", "女", "Hallo, hoe gaan dit vandag?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-kiran_ne", "Kiran", "尼泊尔语", "男", "नमस्ते, आज तपाईंलाई कस्तो छ?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-zorka_be", "Zorka", "白俄罗斯语", "女", "Прывітанне, як справы сёння?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-nilaav_ml", "Nilaav", "马拉雅拉姆语", "女", "നമസ്കാരം, ഇന്ന് സുഖമാണോ?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-staer_lb", "Staer", "卢森堡语", "女", "Moien, wéi geet et dir haut?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-drita_sq", "Drita", "阿尔巴尼亚语", "男", "Përshëndetje, si jeni sot?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-nila_ta", "Nila", "泰米尔语", "女", "வணக்கம், இன்று எப்படி இருக்கிறீர்கள்?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-aruna_si", "Aruna", "僧伽罗语", "男", "ආයුබෝවන්, අද ඔබට කොහොමද?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-vennela_te", "Vennela", "泰卢固语", "男", "నమస్కారం, ఈ రోజు ఎలా ఉన్నారు?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-sade_et", "Sade", "爱沙尼亚语", "女", "Tere, kuidas sul täna läheb?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-bituon_ceb", "Bituon", "宿务语", "男", "Kumusta ka karon?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-vedrina_bs", "Vedrina", "波斯尼亚语", "女", "Zdravo, kako si danas?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-layaung_my", "LaYaung", "缅甸语", "男", "မင်္ဂလာပါ၊ ဒီနေ့ နေကောင်းလား။"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-luys_hy", "Luys", "亚美尼亚语", "女", "Բարև, ինչպե՞ս ես այսօր։"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-lumen_la", "Lumen", "拉丁语", "男", "Salve, quomodo te hodie habes?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-birta_is", "Birta", "冰岛语", "男", "Halló, hvernig hefurðu það í dag?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-zerniq_mt", "Zerniq", "马耳他语", "女", "Bonġu, kif int illum?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-nuru_sw", "Nuru", "斯瓦希里语", "女", "Habari yako leo?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-arai_kk", "Arai", "哈萨克语", "男", "Сәлем, бүгін қалайсың?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-zetwal_crs", "Zetwal", "塞舌尔克里奥尔语", "女", "Bonzour, ki mannyer ou ete ozordi?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-zoria_uk", "Zoria", "乌克兰语", "男", "Привіт, як справи сьогодні?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-nagi_ja", "Nagi", "日语", "男", "こんにちは。今日はどんな一日でしたか？"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-haneul_ko", "Haneul", "韩语", "男", "안녕하세요. 오늘 하루는 어떠셨나요?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-aube_fr", "Aube", "法语", "女", "Bonjour, comment allez-vous aujourd’hui ?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-lerche_de", "Lerche", "德语", "女", "Hallo, wie geht es dir heute?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-veter_ru", "Veter", "俄语", "男", "Здравствуйте, как у вас дела сегодня?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-rugiada_it", "Rugiada", "意大利语", "女", "Ciao, come stai oggi?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-albor_es", "Albor", "西班牙语", "男", "Hola, ¿cómo estás hoy?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-farol_pt", "Farol", "葡萄牙语", "男", "Olá, como está hoje?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-naseem_ar", "Naseem", "阿拉伯语", "男", "مرحبًا، كيف حالك اليوم؟"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-embun_id", "Embun", "印尼语", "男", "Halo, apa kabar hari ini?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-may_vi", "May", "越南语", "男", "Xin chào, hôm nay bạn thế nào?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-bayu_ms", "Bayu", "马来语", "男", "Selamat pagi, apa khabar hari ini?"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-sailom_th", "Sailom", "泰语", "男", "สวัสดี วันนี้เป็นอย่างไรบ้าง"));
        sounds.add(flash("qwen-audio-3.1-tts-flash-hiraya_tl", "Hiraya", "菲律宾语（他加禄语）", "女", "Kumusta ka ngayong araw?"));
        // The four multilingual presets share vendor IDs. Keep existing Flash preferences intact.
        for (var s : SHARED) {
            sounds.add(new Sound("plus:" + s.id(), s.name(), "OK", false, "Plus",
                    s.language(), s.gender(), s.sample()));
        }
        return List.copyOf(sounds);
    }

    private static Sound flash(String id, String name, String language, String gender, String sample) {
        return new Sound(id, name, "OK", false, "Flash", language, gender, sample);
    }
}
