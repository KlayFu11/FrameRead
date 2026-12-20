// Web 端对 extension/lib 共享纯 ESM 契约的唯一导入出口。
export { clientErrorAction, restoredReportNotice } from '../../extension/lib/clientErrors.js'
export {
  createImportJournal,
  needsImportReconciliation,
  sourceErrorText,
  sourceSummaryText
} from '../../extension/lib/sourceImport.js'
