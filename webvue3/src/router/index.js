// src/router/index.js
import { createRouter, createWebHistory } from 'vue-router'
import HomeView from '../views/HomeView.vue'
import SongsView from '../views/SongsView.vue'
import PublishView from '../views/PublishView.vue'
import ProcessesView from '../views/ProcessesView.vue'
import PropertiesView from '../views/PropertiesView.vue'
import LlmView from '../views/LlmView.vue'
import AuthorsView from '../views/AuthorsView.vue'
import AlbumsView from '../views/AlbumsView.vue'
import SiteUsersView from '../views/SiteUsersView.vue'
import StemJobsView from '../views/StemJobsView.vue'
import SitePlaylistsView from '../views/SitePlaylistsView.vue'
import SongEditorView from '../views/SongEditorView.vue'
import PublicSettingsView from '../views/PublicSettingsView.vue'
import PicturesView from '../views/PicturesView.vue'
import StatsView from '../views/StatsView.vue'
import SyncView from '../views/SyncView.vue'
import TariffsView from '../views/TariffsView.vue'
import PromotionsView from '../views/PromotionsView.vue'
import SponsrSyncView from '../views/SponsrSyncView.vue'
import DictionariesView from '../views/DictionariesView.vue'
import ChatView from '../views/ChatView.vue'
import NewsView from '../views/NewsView.vue'
import PublishTemplatesView from '../views/PublishTemplatesView.vue'
import SubscriptionsView from '../views/SubscriptionsView.vue'
import ListeningHistoryView from '../views/ListeningHistoryView.vue'
import ShareLinksView from '../views/ShareLinksView.vue'
import YandexMusicView from '../views/YandexMusicView.vue'

const routes = [
  {
    path: '/',
    name: 'home',
    component: HomeView,
  },
  {
    path: '/songs',
    name: 'songs',
    component: SongsView,
  },
  {
    path: '/publish',
    name: 'publish',
    component: PublishView,
  },
  {
    path: '/processes',
    name: 'processes',
    component: ProcessesView,
  },
  {
    path: '/properties',
    name: 'properties',
    component: PropertiesView,
  },
  {
    path: '/llm',
    name: 'llm',
    component: LlmView,
  },
  {
    path: '/authors',
    name: 'authors',
    component: AuthorsView,
  },
  {
    path: '/albums',
    name: 'albums',
    component: AlbumsView,
  },
  {
    path: '/pictures',
    name: 'pictures',
    component: PicturesView,
  },
  {
    path: '/siteusers',
    name: 'siteusers',
    component: SiteUsersView,
  },
  {
    path: '/siteplaylists',
    name: 'siteplaylists',
    component: SitePlaylistsView,
  },
  {
    path: '/stemjobs',
    name: 'stemjobs',
    component: StemJobsView,
  },
  {
    path: '/songeditor',
    name: 'songeditor',
    component: SongEditorView,
  },
  {
    path: '/publicsettings',
    name: 'publicsettings',
    component: PublicSettingsView,
  },
  {
    path: '/stats',
    name: 'stats',
    component: StatsView,
  },
  {
    path: '/sync',
    name: 'sync',
    component: SyncView,
  },
  {
    path: '/tariffs',
    name: 'tariffs',
    component: TariffsView,
  },
  {
    path: '/promotions',
    name: 'promotions',
    component: PromotionsView,
  },
  {
    path: '/sponsrsync',
    name: 'sponsrsync',
    component: SponsrSyncView,
  },
  {
    path: '/dictionaries',
    name: 'dictionaries',
    component: DictionariesView,
  },
  {
    path: '/chat',
    name: 'chat',
    component: ChatView,
  },
  {
    path: '/news',
    name: 'news',
    component: NewsView,
  },
  {
    path: '/publish-templates',
    name: 'publish-templates',
    component: PublishTemplatesView,
  },
  {
    path: '/player/:id',
    name: 'player',
    component: () => import('../views/PlayerView.vue'),
  },
  {
    path: '/subscriptions',
    name: 'subscriptions',
    component: SubscriptionsView,
  },
  {
    path: '/listeninghistory',
    name: 'listeninghistory',
    component: ListeningHistoryView,
  },
  {
    path: '/sharelinks',
    name: 'sharelinks',
    component: ShareLinksView,
  },
  {
    path: '/yandex-music',
    name: 'yandex-music',
    component: YandexMusicView,
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
})

export default router
