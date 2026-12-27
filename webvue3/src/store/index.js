import { createStore } from 'vuex'

// Импортируйте ваши будущие модули
import song from '../components/Songs/store'
import songFilter from '../components/Songs/filter/store'
import smartCopy from '../components/Common/SmartCopy/store'
import healthReport from '../components/Common/HealthReport/store'
import monitor from '../components/Common/Monitor/store'
import fileExplorer from '../components/Common/FileExplorer/store'
import processes from '../components/Processes/store'
import properties from '../components/Properties/store'
import authors from '../components/Authors/store'
import albums from '../components/Albums/store'
import siteUsers from '../components/SiteUsers/store'
import sitePlaylists from '../components/SitePlaylists/store'
import songEditor from '../components/SongEditor/store'
import publicSettings from '../components/PublicSettings/store'
import pictures from '../components/Pictures/store'
import processFilter from '../components/Processes/filter/store'
import propertiesFilter from '../components/Properties/filter/store'
import authorsFilter from '../components/Authors/filter/store'
import albumsFilter from '../components/Albums/filter/store'
import siteUsersFilter from '../components/SiteUsers/filter/store'
import picturesFilter from '../components/Pictures/filter/store'
import publish from '../components/Publish/store'
import publishFilter from '../components/Publish/filter/store'
import common from '../components/Common/store'
import stats from '../components/Stats/store'
import sync from '../components/Sync/store'
import tariffs from '../components/Tariffs/store'
import promotions from '../components/Promotions/store'
import sponsrSync from '../components/SponsrSync/store'
import dictionaries from '../components/Dictionaries/store'
import dictionariesFilter from '../components/Dictionaries/filter/store'
import chat from '../components/Chat/store'
import news from '../components/News/store'
import stemJobs from '../components/StemJobs/store'
import subscriptions from '../components/Subscriptions/store'
import listeningHistory from '../components/ListeningHistory/store'
import listeningHistoryFilter from '../components/ListeningHistory/filter/store'
import shareLinks from '../components/ShareLinks/store'
import yandexMusic from '../components/YandexMusic/store'
import tableSettings from './modules/tableSettings'
import { useToast } from 'bootstrap-vue-next'

export default createStore({
  components: {
    useToast,
  },
  modules: {
    song,
    publish,
    processes,
    properties,
    authors,
    albums,
    siteUsers,
    sitePlaylists,
    songEditor,
    publicSettings,
    pictures,
    common,
    stats,
    sync,
    tariffs,
    promotions,
    sponsrSync,
    dictionaries,
    chat,
    news,
    stemJobs,
    subscriptions,
    listeningHistory,
    listeningHistoryFilter,
    shareLinks,
    yandexMusic,
    tableSettings,
    songFilter,
    smartCopy,
    healthReport,
    monitor,
    fileExplorer,
    processFilter,
    propertiesFilter,
    authorsFilter,
    albumsFilter,
    siteUsersFilter,
    picturesFilter,
    publishFilter,
    dictionariesFilter,
  },

  state: {
    stompClientSongs: null,
  },
  mutations: {
    // мутации
  },
  actions: {},
  getters: {
    // геттеры
  },
})
